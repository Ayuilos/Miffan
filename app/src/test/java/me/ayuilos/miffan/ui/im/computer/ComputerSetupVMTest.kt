package me.ayuilos.miffan.ui.im.computer

import androidx.lifecycle.ViewModelStore
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchUnknownHostKeyException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.ayuilos.miffan.data.ai.computer.ComputerStatusRecord
import me.ayuilos.miffan.data.ai.computer.ComputerStatusStore
import me.ayuilos.miffan.data.ai.computer.CuaUpdateState
import me.ayuilos.miffan.data.ai.computer.CuaUpdates
import me.ayuilos.miffan.data.ai.computer.PartnerComputers
import me.ayuilos.miffan.data.ai.computer.RemoteComputerControl
import me.ayuilos.miffan.data.ai.computer.RemoteComputerRegistry
import me.ayuilos.miffan.data.datastore.Settings
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.db.entity.RemoteHostEntity
import me.ayuilos.miffan.data.db.entity.RemoteScreenAuth
import me.ayuilos.miffan.data.db.entity.RemoteScreenEndpoint
import me.ayuilos.miffan.data.db.entity.SshKeyEntity
import me.ayuilos.miffan.data.db.entity.WorkspaceEntity
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.remote.NearbyComputer
import me.ayuilos.miffan.data.remote.NearbyNameSource
import me.ayuilos.miffan.data.remote.NearbyNetwork
import me.ayuilos.miffan.data.remote.NearbySystem
import me.ayuilos.miffan.data.repository.RemoteMachineProbe
import me.ayuilos.miffan.data.repository.KeySignInCheck
import me.ayuilos.miffan.data.repository.RemoteCuaUpdateCheck
import me.ayuilos.miffan.data.repository.RemoteScreenRepository
import me.ayuilos.miffan.data.repository.WorkspaceRepository
import me.rerere.workspace.RemoteAuthentication
import me.rerere.workspace.RemoteConnectException
import me.rerere.workspace.RemoteHostKey
import me.rerere.workspace.RemotePasswordSignInFailure
import me.rerere.workspace.WorkspaceCommandResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

class ComputerSetupVMTest {
    private val viewModels = ViewModelStore()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        viewModels.clear()
        Dispatchers.resetMain()
    }

    private class Fixture {
        var host = RemoteHostEntity(
            id = "host", name = "Server", host = "server.internal", port = 22, username = "user",
            authType = "PASSWORD", trustedHostKeySha256 = "fingerprint", createdAt = 1, updatedAt = 1,
        )
        val key = RemoteHostKey("ssh-ed25519", "new fingerprint")
        val appKey = SshKeyEntity("key", "Miffan", "ssh-ed25519", "ssh-ed25519 AAAA miffan", "fp", 1, 1)
        val workspaceId = Uuid.random().toString()
        val settings = MutableStateFlow(Settings(assistants = emptyList()))
        val workspaceList = MutableStateFlow<List<WorkspaceEntity>>(emptyList())
        val store = mockk<SettingsStore>()
        val workspaces = mockk<WorkspaceRepository>()
        val screens = mockk<RemoteScreenRepository>()
        val registry = mockk<RemoteComputerRegistry>()
        val computers = mockk<PartnerComputers>()
        val updateStates = MutableStateFlow<Map<String, CuaUpdateState>>(emptyMap())
        val updates = mockk<CuaUpdates>(relaxed = true)
        val statuses = mockk<ComputerStatusStore>(relaxed = true)
        val control = RemoteComputerControl()
        val relaySetup = mockk<me.ayuilos.miffan.data.repository.relay.RemoteRelaySetup>(relaxed = true)
        val spaceSetup = mockk<me.ayuilos.miffan.data.ai.computer.PartnerSpaceSetup>(relaxed = true).also {
            every { it.jobs } returns MutableStateFlow(emptyMap())
        }
        val probe = RemoteMachineProbe(
            helper = 5, os = "linux", arch = "x86_64",
            session = RemoteMachineProbe.Session(present = true, type = "wayland"),
            cua = RemoteMachineProbe.Cua(path = "/usr/bin/cua-driver", version = "0.35.4", min = "0.34.0", ok = true),
            vnc = RemoteMachineProbe.Vnc(server = "wayvnc"),
        )

        init {
            every { updates.states } returns updateStates
            coEvery { updates.check(any(), any(), any()) } returns null
            every { store.settingsFlow } returns settings
            every { workspaces.listFlow() } returns workspaceList
            every { workspaces.listHostsFlow() } returns MutableStateFlow(listOf(host))
            every { workspaces.listSshKeysFlow() } returns MutableStateFlow(listOf(appKey))
            coEvery { workspaces.getSshKeyById("key") } returns appKey
            coEvery { workspaces.getHostById("host") } answers { host }
            coEvery { workspaces.discoverHostKey("host") } returns key
            coEvery { workspaces.trustHostKey("host", any()) } answers { host = host.copy(trustedHostKeySha256 = secondArg()); true }
            coEvery { workspaces.testHost("host") } returns true
            coEvery { workspaces.createHost(any(), any(), any(), any(), any(), any()) } answers { host = host.copy(trustedHostKeySha256 = null); host }
            coEvery { workspaces.updateHost(any(), any(), any(), any(), any(), any(), any()) } returns true
            coEvery { workspaces.executeCommand(any(), any(), any(), any(), any(), any(), any()) } returns WorkspaceCommandResult(0, "", "")
            coEvery { computers.ensureComputerWorkspace("host") } returns workspaceId
            coEvery { computers.bind("host", any()) } returns Unit
            coEvery { screens.probeHost("host", any()) } returns probe
            coEvery { screens.getConfig("host") } returns null
            coEvery { screens.updateConfig(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
            coEvery { screens.streamStatus(any(), any()) } throws IllegalStateException("no sunshine")
        }
    }

    private fun vm(f: Fixture, args: ComputerSetupArgs = ComputerSetupArgs()): ComputerSetupVM =
        ComputerSetupVM(args, f.workspaces, f.screens, f.registry, f.store, f.computers, f.updates, f.statuses, f.control,
            mockk(relaxed = true), f.spaceSetup, f.relaySetup).also {
            viewModels.put(Uuid.random().toString(), it)
        }

    private fun nearby(system: NearbySystem = NearbySystem.LINUX, host: String = "10.0.0.2") =
        NearbyComputer("box", host, 22, system)

    private fun failure(password: RemotePasswordSignInFailure? = null, message: String = "Auth fail") =
        RemoteConnectException("server.internal", JSchException(message), password)

    @Test
    fun `setup starts by finding and leaves on back`() = runTest {
        val vm = vm(Fixture())
        assertEquals(ComputerSetupStep.FIND, vm.state.value.step)
        assertFalse(vm.back())
    }

    @Test
    fun `edit starts at the connection settings without connecting`() = runTest {
        val f = Fixture()
        val vm = vm(f, ComputerSetupArgs(hostId = "host", edit = true))
        runCurrent()
        assertEquals(ComputerSetupStep.MANUAL, vm.state.value.step)
        assertTrue(vm.state.value.editing)
        assertEquals("server.internal", vm.state.value.target?.host)
        assertFalse(vm.back())
        coVerify(exactly = 0) { f.workspaces.testHost(any()) }
    }

    private fun miniBox(hostId: String) = WorkspaceEntity(
        id = Uuid.random().toString(), name = "Box on $hostId", root = "space:$hostId", createdAt = 1, updatedAt = 1,
        kind = WorkspaceEntity.KIND_SPACE, remoteHostId = hostId, spaceName = "miffan-$hostId",
    )

    @Test
    fun `mini boxes the partners leave behind are kept idle unless the user deletes them`() = runTest {
        val f = Fixture()
        val elsewhere = miniBox("other")
        val here = miniBox("host")
        val far = Assistant(workspaceId = Uuid.parse(elsewhere.id))
        val near = Assistant(workspaceId = Uuid.parse(here.id))
        f.workspaceList.value = listOf(elsewhere, here)
        f.settings.value = Settings(assistants = listOf(far, near))
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.share(setOf(far.id, near.id))
        runCurrent()
        // New mini boxes replace both; this desktop only the one on another computer.
        assertEquals(setOf(far.id, near.id), vm.oldSpaces.value.map { it.partnerId }.toSet())
        vm.chooseSpace(false)
        runCurrent()
        assertEquals(listOf(far.id), vm.oldSpaces.value.map { it.partnerId })

        vm.retireOldSpace(far.id, true)
        vm.continueHow()
        runCurrent()
        coVerify { f.computers.bind("host", setOf(far.id, near.id)) }
        verify { f.spaceSetup.retire(match { it.toList() == listOf(elsewhere.id) }) }
    }

    @Test
    fun `checking a saved computer opens on its checks`() = runTest {
        val f = Fixture()
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
        assertEquals(f.workspaceId, vm.state.value.workspaceId)
        assertEquals(f.probe, vm.state.value.probe)
        assertTrue(vm.state.value.ready)
        assertFalse(vm.back())
    }

    @Test
    fun `a status page offers a newer helper and saves what it found`() = runTest {
        val f = Fixture()
        coEvery { f.updates.check("host", any(), any()) } returns
            RemoteCuaUpdateCheck(currentVersion = "0.35.4", latestVersion = "0.37.0", updateAvailable = true)
        val vm = vm(f, ComputerSetupArgs(hostId = "host", status = true))
        runCurrent()
        assertTrue(vm.statusPage)
        assertTrue(vm.state.value.ready)
        assertEquals("0.37.0", vm.state.value.cuaUpdateTo)
        assertEquals(0, vm.state.value.pendingCount)
        verify { f.statuses.put("host", match<ComputerStatusRecord> { it.pending == 0 && it.updateTo == "0.37.0" }) }
        vm.updateCuaDriver()
        verify { f.updates.start("host", any(), "/usr/bin/cua-driver", "0.35.4", "0.37.0") }
    }

    @Test
    fun `setup never asks for helper updates`() = runTest {
        val f = Fixture()
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        coVerify(exactly = 0) { f.updates.check(any(), any(), any()) }
        assertNull(vm.state.value.cuaUpdateTo)
    }

    @Test
    fun `a first connection trusts the computer by itself`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(trustedHostKeySha256 = null)
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        coVerify { f.workspaces.trustHostKey("host", "new fingerprint") }
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
    }

    @Test
    fun `a changed identity stops at the warning`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.testHost("host") } throws RemoteConnectException("server.internal", mockk<JSchUnknownHostKeyException>(relaxed = true))
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        assertEquals(ComputerSetupStep.VERIFY, vm.state.value.step)
        assertEquals(f.key, vm.state.value.hostKey)
        coVerify(exactly = 0) { f.workspaces.trustHostKey(any(), any()) }
    }

    @Test
    fun `a found computer asks for its account, Windows for its script`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        vm.pickNearby(nearby())
        assertEquals(ComputerSetupStep.SIGN_IN, vm.state.value.step)
        assertEquals("10.0.0.2", vm.state.value.target?.host)
        assertTrue(vm.back())
        vm.pickNearby(nearby(NearbySystem.WINDOWS))
        assertEquals(ComputerSetupStep.WINDOWS, vm.state.value.step)
    }

    @Test
    fun `a found computer Miffan already knows is checked again`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        runCurrent()
        vm.pickNearby(nearby(host = "server.internal"))
        runCurrent()
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
        coVerify(exactly = 0) { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) }
        // Back from the checks returns to finding, never to signing in.
        assertTrue(vm.back())
        assertEquals(ComputerSetupStep.FIND, vm.state.value.step)
    }

    @Test
    fun `the same computer found on another network is the saved one`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        runCurrent()
        vm.pickNearby(NearbyComputer("frigate", "100.64.0.5", 22, NearbySystem.UNKNOWN,
            network = NearbyNetwork.TAILSCALE, hostKey = "fingerprint"))
        runCurrent()
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
        coVerify(exactly = 0) { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the other system of a dual-boot computer is a computer of its own`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        runCurrent()
        vm.pickNearby(NearbyComputer("cachyos", "server.internal", 22, NearbySystem.UNKNOWN, hostKey = "another fingerprint"))
        runCurrent()
        assertEquals(ComputerSetupStep.SIGN_IN, vm.state.value.step)
        vm.signIn("user", "password")
        runCurrent()
        // Same address and account as the saved one, but another identity: saved anew, not over it.
        coVerify { f.workspaces.createHost("cachyos", "server.internal", 22, "user", any(), null) }
    }

    @Test
    fun `a saved computer is known at any of its addresses`() {
        val host = Fixture().host.copy(trustedHostKeySha256 = null, alternateAddresses = "[{\"host\":\"100.64.0.5\",\"port\":22}]")
        val tailscale = NearbyComputer(null, "100.64.0.5", 22, NearbySystem.UNKNOWN, network = NearbyNetwork.TAILSCALE)
        assertEquals(host, listOf(host).savedMatch(tailscale))
        // Another identity at that address is a different computer: its other system on a dual-boot machine.
        val other = tailscale.copy(hostKey = "another fingerprint")
        val pinned = host.copy(trustedHostKeySha256 = "fingerprint")
        assertEquals(pinned, listOf(pinned).sharingAddressWith(other))
        assertNull(listOf(pinned).savedMatch(other))
    }

    @Test
    fun `a saved computer's identity at a new address is remembered`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.learnHostAddress(any(), any(), any(), any()) } returns true
        val vm = vm(f)
        runCurrent()
        val seen = NearbyComputer(null, "100.64.0.5", 22, NearbySystem.UNKNOWN, network = NearbyNetwork.TAILSCALE, hostKey = "fingerprint")
        vm.learnAddresses(listOf(seen, seen.copy(host = "10.0.0.9", hostKey = "someone else")))
        vm.learnAddresses(listOf(seen))
        runCurrent()
        coVerify(exactly = 1) { f.workspaces.learnHostAddress("host", "100.64.0.5", 22, "fingerprint") }
        coVerify(exactly = 0) { f.workspaces.learnHostAddress(any(), "10.0.0.9", any(), any()) }
    }

    @Test
    fun `addresses are added and removed on the connection settings`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.addHostAddress(any(), any(), any()) } returns true
        coEvery { f.workspaces.removeHostAddress(any(), any(), any()) } returns true
        val vm = vm(f, ComputerSetupArgs(hostId = "host", edit = true))
        runCurrent()
        vm.addAddress(" 100.64.0.5:2222 ")
        vm.addAddress("cachyos.ts.net")
        vm.removeAddress(me.ayuilos.miffan.data.db.entity.RemoteHostAddress("server.internal", 22))
        runCurrent()
        coVerify { f.workspaces.addHostAddress("host", "100.64.0.5", 2222) }
        coVerify { f.workspaces.addHostAddress("host", "cachyos.ts.net", 22) }
        coVerify { f.workspaces.removeHostAddress("host", "server.internal", 22) }
    }

    @Test
    fun `a guessed name gives way to the computer's own after sign-in`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) } answers {
            f.host = f.host.copy(name = firstArg(), trustedHostKeySha256 = null); f.host
        }
        coEvery { f.screens.probeHost("host", any()) } returns f.probe.copy(hostname = "cachyos-x8664", os = "linux")
        coEvery { f.workspaces.getById(f.workspaceId) } returns workspace(f.workspaceId).copy(name = "frigate")
        coEvery { f.workspaces.isNameTaken("cachyos-x8664", f.workspaceId) } returns false
        coEvery { f.workspaces.rename(f.workspaceId, "cachyos-x8664") } returns true
        val vm = vm(f)
        vm.pickNearby(NearbyComputer("frigate", "100.64.0.5", 22, NearbySystem.UNKNOWN,
            network = NearbyNetwork.TAILSCALE, nameSource = NearbyNameSource.TAILSCALE_DNS))
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify { f.workspaces.updateHost("host", "cachyos-x8664", "server.internal", 22, any(), null, null) }
        coVerify { f.workspaces.rename(f.workspaceId, "cachyos-x8664") }
    }

    @Test
    fun `a guessed name stays when another saved computer already has the computer's own`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) } answers {
            f.host = f.host.copy(name = firstArg(), trustedHostKeySha256 = null); f.host
        }
        val other = f.host.copy(id = "other", name = "cachyos-x8664", host = "192.168.1.5")
        every { f.workspaces.listHostsFlow() } answers { MutableStateFlow(listOf(f.host, other)) }
        coEvery { f.screens.probeHost("host", any()) } returns f.probe.copy(hostname = "cachyos-x8664", os = "linux")
        val vm = vm(f)
        vm.pickNearby(NearbyComputer("frigate", "100.64.0.5", 22, NearbySystem.UNKNOWN,
            network = NearbyNetwork.TAILSCALE, nameSource = NearbyNameSource.TAILSCALE_DNS))
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify(exactly = 0) { f.workspaces.updateHost("host", "cachyos-x8664", any(), any(), any(), any(), any()) }
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a name the computer announced itself is kept`() = runTest {
        val f = Fixture()
        coEvery { f.screens.probeHost("host", any()) } returns f.probe.copy(hostname = "macbook")
        val vm = vm(f)
        vm.pickNearby(NearbyComputer("Ekk's MacBook Pro", "10.0.0.2", 22, NearbySystem.MAC, nameSource = NearbyNameSource.MDNS))
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify(exactly = 0) { f.workspaces.updateHost("host", "macbook", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a saved computer that refuses its sign-in asks to sign in again`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.testHost("host") } throws failure(RemotePasswordSignInFailure.REJECTED)
        val vm = vm(f)
        runCurrent()
        vm.pickNearby(nearby(host = "server.internal"))
        runCurrent()
        assertEquals(ComputerSetupStep.PASSWORD, vm.state.value.step)
        assertEquals("user", vm.state.value.username)
        assertNotNull(vm.state.value.error)
        assertTrue(vm.back())
        assertEquals(ComputerSetupStep.FIND, vm.state.value.step)
    }

    @Test
    fun `a saved computer that refuses the key asks for the key again`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY", sshKeyId = "key")
        coEvery { f.workspaces.testHost("host") } throws failure()
        val vm = vm(f)
        runCurrent()
        vm.pickNearby(nearby(host = "server.internal"))
        runCurrent()
        assertEquals(ComputerSetupStep.KEY, vm.state.value.step)
        assertTrue(vm.state.value.keyRefused)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a new computer does not inherit another computer's account`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.setUsername("ekk")
        assertTrue(vm.back())
        vm.pickNearby(nearby())
        assertEquals("ekk", vm.state.value.username)
        assertTrue(vm.back())
        vm.pickNearby(nearby(host = "10.0.0.3"))
        assertEquals("", vm.state.value.username)
    }

    @Test
    fun `a computer that still has Miffan's key signs in without a password`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.checkKeySignIn("10.0.0.2", 22, "ekk", "key") } returns KeySignInCheck.ACCEPTED
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.continueWithAccount("ekk")
        runCurrent()
        coVerify { f.workspaces.createHost("box", "10.0.0.2", 22, "ekk", null, "key") }
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
    }

    @Test
    fun `a computer without Miffan's key asks for the password next`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.checkKeySignIn(any(), any(), any(), any()) } returns KeySignInCheck.REFUSED
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.continueWithAccount("ekk")
        runCurrent()
        assertEquals(ComputerSetupStep.PASSWORD, vm.state.value.step)
        assertEquals("ekk", vm.state.value.username)
        coVerify(exactly = 0) { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) }
        // Changing the account goes back to it.
        assertTrue(vm.back())
        assertEquals(ComputerSetupStep.SIGN_IN, vm.state.value.step)
    }

    @Test
    fun `password sign-in saves the computer, authorizes the key and switches to it`() = runTest {
        val f = Fixture()
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify { f.workspaces.createHost("box", "10.0.0.2", 22, "ekk", RemoteAuthentication.Password("password"), null) }
        coVerify { f.workspaces.trustHostKey("host", "new fingerprint") }
        coVerify { f.workspaces.executeCommand(f.workspaceId, match { "ssh-ed25519 AAAA miffan" in it && "authorized_keys" in it }, any(), any(), any(), any(), any()) }
        coVerify { f.workspaces.updateHost("host", any(), any(), any(), "user", null, "key") }
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `password stays when the computer refuses the authorized key`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.testHost("host") } returnsMany listOf(true, false, true)
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify { f.workspaces.updateHost("host", any(), any(), any(), any(), RemoteAuthentication.Password("password"), null) }
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
    }

    @Test
    fun `a computer without password sign-in moves to the key on the same computer`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.testHost("host") } throws failure(RemotePasswordSignInFailure.NOT_OFFERED) andThen true
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.signIn("ekk", "password")
        runCurrent()
        assertEquals(ComputerSetupStep.KEY, vm.state.value.step)
        assertTrue(vm.state.value.passwordRefused)
        assertNull(vm.state.value.error)
        vm.signInWithKey("ekk")
        runCurrent()
        coVerify(exactly = 1) { f.workspaces.createHost(any(), any(), any(), any(), any(), any()) }
        coVerify { f.workspaces.updateHost("host", any(), any(), any(), "ekk", null, "key") }
        assertEquals(ComputerSetupStep.READY, vm.state.value.step)
    }

    @Test
    fun `a wrong password is an error where it happened`() = runTest {
        val f = Fixture()
        val error = failure(RemotePasswordSignInFailure.REJECTED)
        coEvery { f.workspaces.testHost("host") } throws error
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.signIn("ekk", "wrong")
        runCurrent()
        assertEquals(ComputerSetupStep.SIGN_IN, vm.state.value.step)
        assertEquals(error, vm.state.value.error)
    }

    @Test
    fun `a key not yet authorized says so quietly and retries only a few times`() = runTest {
        val f = Fixture()
        coEvery { f.workspaces.testHost("host") } throws failure()
        val vm = vm(f)
        vm.pickNearby(nearby())
        vm.useKey()
        vm.signInWithKey("ekk")
        runCurrent()
        assertEquals(ComputerSetupStep.KEY, vm.state.value.step)
        assertTrue(vm.state.value.keyRefused)
        assertNull(vm.state.value.error)
        repeat(10) {
            vm.signInWithKey("ekk", quiet = true)
            runCurrent()
        }
        // One visible try plus four quiet ones.
        coVerify(exactly = 5) { f.workspaces.testHost("host") }
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a Mac reuses the sign-in password for Screen Sharing`() = runTest {
        val f = Fixture()
        coEvery { f.screens.probeHost("host", any()) } returns f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.registry.permissions(f.workspaceId, false) } returns null
        val vm = vm(f)
        vm.pickNearby(nearby(NearbySystem.MAC))
        vm.signIn("ekk", "password")
        runCurrent()
        coVerify { f.screens.updateConfig("host", true, RemoteScreenEndpoint.Helper, RemoteScreenAuth.MACOS_ACCOUNT, "user", "password", any(), any()) }
        assertEquals("user", vm.state.value.macAccount)
    }

    @Test
    fun `quietRecheck picks up Mac permissions granted manually without re-probing the machine`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.screens.probeHost("host", any()) } returns macProbe
        coEvery { f.registry.permissions(f.workspaceId, false) } returnsMany listOf(
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false),
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true),
        )
        val vm = vm(f)
        vm.pickNearby(nearby(NearbySystem.MAC))
        vm.signIn("ekk", "password")
        runCurrent()
        assertFalse(vm.state.value.ready)
        assertEquals(me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false), vm.state.value.permissions)

        vm.quietRecheck()
        runCurrent()
        assertTrue(vm.state.value.ready)
        assertEquals(me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true), vm.state.value.permissions)
        coVerify(exactly = 1) { f.screens.probeHost("host", any()) }
    }

    @Test
    fun `requestMacPermissions runs the trusted helper flow and polls until granted`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.screens.probeHost("host", any()) } returns macProbe
        coEvery { f.screens.requestMacPermissions(f.workspaceId) } returns Unit
        coEvery { f.registry.permissions(f.workspaceId, false) } returnsMany listOf(
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false, directCaptureReady = false),
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false, directCaptureReady = false),
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true, directCaptureReady = true, verifiedAt = "2026-12-19T12:00:00Z"),
        )

        val vm = vm(f)
        vm.pickNearby(nearby(NearbySystem.MAC))
        vm.signIn("ekk", "password")
        runCurrent()
        assertFalse(vm.state.value.ready)

        vm.requestMacPermissions()
        runCurrent()
        assertFalse(vm.state.value.ready)
        assertTrue(vm.state.value.waitingForMacPermissions)

        advanceTimeBy(3_000L)
        runCurrent()
        assertTrue(vm.state.value.ready)
        assertFalse(vm.state.value.waitingForMacPermissions)
        coVerify(exactly = 1) { f.screens.requestMacPermissions(f.workspaceId) }
        coVerify(exactly = 0) { f.registry.permissions(f.workspaceId, true) }
    }

    @Test
    fun `requestMacPermissions finds the workspace after a failed first connection and a recheck`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.workspaces.testHost("host") } throws IllegalStateException("offline")
        coEvery { f.screens.probeHost("host", any()) } returns macProbe
        coEvery { f.screens.requestMacPermissions(f.workspaceId) } returns Unit
        coEvery { f.registry.permissions(f.workspaceId, false) } returns
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false, directCaptureReady = false)

        val vm = vm(f, ComputerSetupArgs(hostId = "host", status = true))
        runCurrent()
        // The first connection failed before the workspace was resolved.
        assertNull(vm.state.value.workspaceId)

        coEvery { f.workspaces.testHost("host") } returns true
        vm.reprobe()
        runCurrent()
        assertEquals(f.workspaceId, vm.state.value.workspaceId)
        assertNotNull(vm.state.value.probe)
        assertNull(vm.state.value.error)

        vm.requestMacPermissions()
        runCurrent()
        assertNull(vm.state.value.error)
        coVerify(exactly = 1) { f.screens.requestMacPermissions(f.workspaceId) }
    }

    @Test
    fun `requestMacPermissions resolves the workspace when a finished helper update brought the probe first`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.workspaces.testHost("host") } throws IllegalStateException("offline")
        coEvery { f.screens.requestMacPermissions(f.workspaceId) } returns Unit
        coEvery { f.registry.permissions(f.workspaceId, false) } returns
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(false, false, directCaptureReady = false)

        val vm = vm(f, ComputerSetupArgs(hostId = "host", status = true))
        runCurrent()
        assertNull(vm.state.value.workspaceId)

        f.updateStates.value = mapOf("host" to CuaUpdateState.Updated(macProbe))
        runCurrent()
        assertNotNull(vm.state.value.probe)

        vm.requestMacPermissions()
        runCurrent()
        assertNull(vm.state.value.error)
        assertEquals(f.workspaceId, vm.state.value.workspaceId)
        coVerify(exactly = 1) { f.screens.requestMacPermissions(f.workspaceId) }
    }

    @Test
    fun `afterProbe probes screenshot once when base grants are on without verification file`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.screens.probeHost("host", any()) } returns macProbe
        coEvery { f.registry.permissions(f.workspaceId, false) } returns
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true, directCaptureReady = false)
        coEvery { f.registry.desktopScreenshot(f.workspaceId) } returns byteArrayOf(1, 2, 3)

        val vm = vm(f)
        vm.pickNearby(nearby(NearbySystem.MAC))
        vm.signIn("ekk", "password")
        runCurrent()

        assertTrue(vm.state.value.ready)
        coVerify(exactly = 1) { f.registry.desktopScreenshot(f.workspaceId) }
    }

    @Test
    fun `checkPartner downgrade survives quietRecheck with stale verification until fresh grant arrives`() = runTest {
        val f = Fixture()
        val macProbe = f.probe.copy(
            os = "macos", session = RemoteMachineProbe.Session(present = true, type = "quartz"),
            vnc = RemoteMachineProbe.Vnc(server = "macos-screen-sharing", running = true),
        )
        coEvery { f.screens.probeHost("host", any()) } returns macProbe
        coEvery { f.registry.permissions(f.workspaceId, false) } returnsMany listOf(
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true, directCaptureReady = true, verifiedAt = "old"),
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true, directCaptureReady = true, verifiedAt = "old"),
            me.ayuilos.miffan.data.ai.computer.ComputerPermissions(true, true, directCaptureReady = true, verifiedAt = "new"),
        )
        coEvery { f.registry.desktopScreenshot(f.workspaceId) } throws
            me.ayuilos.miffan.data.ai.computer.DirectCaptureConsentRequiredException("direct_capture_consent_required")

        val vm = vm(f)
        vm.pickNearby(nearby(NearbySystem.MAC))
        vm.signIn("ekk", "password")
        runCurrent()
        assertTrue(vm.state.value.ready)

        vm.checkPartner()
        runCurrent()
        assertTrue(vm.state.value.error is me.ayuilos.miffan.data.ai.computer.DirectCaptureConsentRequiredException)
        assertEquals(false, vm.state.value.permissions?.directCaptureReady)

        // Stale verification timestamp must NOT flip READY back to green.
        vm.quietRecheck()
        runCurrent()
        assertFalse(vm.state.value.ready)
        assertEquals(false, vm.state.value.permissions?.directCaptureReady)

        // Fresh verification timestamp clears the sticky downgrade.
        vm.quietRecheck()
        runCurrent()
        assertTrue(vm.state.value.ready)
    }

    @Test
    fun `sharing binds the partners and finishes without a way back`() = runTest {
        val f = Fixture()
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        assertEquals(ComputerSetupStep.SHARE, vm.state.value.step)
        val ids = setOf(Uuid.random())
        vm.bind(ids)
        runCurrent()
        coVerify { f.computers.bind("host", ids) }
        assertEquals(ComputerSetupStep.DONE, vm.state.value.step)
        assertFalse(vm.back())
    }

    @Test
    fun `bound partners follow all remote workspaces of the computer`() = runTest {
        val f = Fixture()
        val one = workspace()
        val other = workspace(hostId = "other")
        val partners = listOf(one, other).map { Assistant(workspaceId = Uuid.parse(it.id)) }
        f.workspaceList.value = listOf(one, other)
        f.settings.value = f.settings.value.copy(assistants = partners)
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        assertEquals(setOf(partners[0].id), vm.boundPartnerIds.value)
    }

    private fun workspace(id: String = Uuid.random().toString(), hostId: String = "host") = WorkspaceEntity(
        id = id, name = "Remote", root = "remote:$id", createdAt = 1, updatedAt = 1,
        kind = WorkspaceEntity.KIND_REMOTE, remoteHostId = hostId, remotePath = "/home/user",
    )

    @Test
    fun `a password computer goes straight on to sharing`() = runTest {
        val f = Fixture()
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        assertEquals(ComputerSetupStep.SHARE, vm.state.value.step)
    }

    @Test
    fun `a key computer is offered the relay and can turn it on`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY")
        val probe = me.ayuilos.miffan.data.repository.relay.RelayProbe(1200, 300,
            me.rerere.workspace.relay.RelayPolicy(), me.rerere.workspace.relay.RelayUsage())
        coEvery { f.relaySetup.probe("host") } returns probe
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        assertEquals(ComputerSetupStep.AWAY, vm.state.value.step)
        assertNull(vm.state.value.away)
        vm.enableAway(null, null)
        runCurrent()
        coVerify { f.relaySetup.enable(f.workspaceId, "host",
            me.rerere.workspace.relay.RelayEndpoint(me.ayuilos.miffan.data.repository.relay.OFFICIAL_RELAY_URL), any()) }
        assertEquals(me.ayuilos.miffan.ui.im.computer.AwayProgress(3, failed = false, probe = probe), vm.state.value.away)
        vm.leaveAway()
        assertEquals(ComputerSetupStep.SHARE, vm.state.value.step)
    }

    @Test
    fun `a failed relay try keeps the relay and can try again`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY")
        coEvery { f.relaySetup.probe("host") } throws java.io.IOException("relay unreachable")
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        vm.enableAway("https://relay.example.com", "code")
        runCurrent()
        coVerify { f.relaySetup.enable(f.workspaceId, "host", me.rerere.workspace.relay.RelayEndpoint("https://relay.example.com", "code"), any()) }
        assertEquals(true, vm.state.value.away?.failed)
        assertNull(vm.state.value.error)
        vm.retryAway()
        runCurrent()
        coVerify(exactly = 2) { f.relaySetup.probe("host") }
    }

    @Test
    fun `a failed install returns to the choice with the error`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY")
        coEvery { f.relaySetup.enable(any(), any(), any(), any()) } throws
            me.ayuilos.miffan.data.repository.relay.RelaySetupException("checksum_mismatch", "bad download")
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        vm.enableAway(null, null)
        runCurrent()
        assertNull(vm.state.value.away)
        assertEquals("checksum_mismatch",
            (vm.state.value.error as? me.ayuilos.miffan.data.repository.relay.RelaySetupException)?.reason)
    }

    @Test
    fun `a plain http relay address is refused before anything runs`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY")
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        vm.enableAway("http://relay.example.com", null)
        runCurrent()
        assertTrue(vm.state.value.error is IllegalArgumentException)
        coVerify(exactly = 0) { f.relaySetup.enable(any(), any(), any(), any()) }
    }

    @Test
    fun `the relay trip waits for a just-installed connector to come online`() = runTest {
        val f = Fixture()
        f.host = f.host.copy(authType = "MANAGED_KEY")
        val probe = me.ayuilos.miffan.data.repository.relay.RelayProbe(1200, 300,
            me.rerere.workspace.relay.RelayPolicy(), me.rerere.workspace.relay.RelayUsage())
        var calls = 0
        coEvery { f.relaySetup.probe("host") } answers {
            calls++
            if (calls < 3) throw java.io.IOException("open", me.rerere.workspace.relay.RelayException("host_offline")) else probe
        }
        val vm = vm(f, ComputerSetupArgs(hostId = "host"))
        runCurrent()
        vm.continueToShare()
        runCurrent()
        vm.enableAway(null, null)
        advanceUntilIdle()
        assertEquals(3, calls)
        assertEquals(false, vm.state.value.away?.failed)
    }
}
