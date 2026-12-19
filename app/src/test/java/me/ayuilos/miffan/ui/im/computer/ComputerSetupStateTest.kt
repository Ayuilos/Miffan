package me.ayuilos.miffan.ui.im.computer

import me.ayuilos.miffan.data.ai.computer.ComputerPermissions
import me.ayuilos.miffan.data.ai.computer.isDirectCaptureConsentRequired
import me.ayuilos.miffan.data.repository.RemoteMachineProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerSetupStateTest {
    private fun probe(
        os: String = "linux",
        session: Boolean = true,
        server: String? = "wayvnc",
        running: Boolean = false,
        cuaOk: Boolean = true,
    ) = RemoteMachineProbe(
        helper = 5, os = os, arch = "x86_64",
        session = RemoteMachineProbe.Session(session, if (os == "macos") "quartz" else "wayland"),
        cua = RemoteMachineProbe.Cua(path = "/usr/local/bin/cua-driver", version = "0.34.0", min = "0.34.0", ok = cuaOk),
        vnc = RemoteMachineProbe.Vnc(server = server, running = running),
    )

    @Test
    fun linuxIsReadyWithoutARunningServerBecauseTheHelperStartsIt() {
        assertTrue(ComputerSetupState(probe = probe()).ready)
    }

    @Test
    fun eachMissingPieceBlocksReadiness() {
        assertFalse(ComputerSetupState(probe = probe(session = false), wantsScreen = true).ready)
        assertFalse(ComputerSetupState(probe = probe(server = "none")).ready)
        assertFalse(ComputerSetupState(probe = probe(cuaOk = false)).ready)
        assertFalse(ComputerSetupState().ready)
    }

    @Test
    fun screenDefaultsOffOnlyWhenNoDesktopWasFound() {
        assertTrue(ComputerSetupState().usesScreen)
        assertTrue(ComputerSetupState(probe = probe()).usesScreen)
        assertFalse(ComputerSetupState(probe = probe(session = false)).usesScreen)
        assertTrue(ComputerSetupState(probe = probe(session = false), wantsScreen = true).usesScreen)
        assertFalse(ComputerSetupState(probe = probe(), wantsScreen = false).usesScreen)
    }

    @Test
    fun withoutTheScreenOnlyTheConnectionCounts() {
        assertTrue(ComputerSetupState(probe = probe(session = false, server = "none", cuaOk = false)).ready)
        // A server or NAS continues once connected, whatever its screen checks say.
        assertTrue(ComputerSetupState(probe = probe(cuaOk = false), wantsScreen = false).ready)
        assertFalse(ComputerSetupState(wantsScreen = false).ready)
    }

    @Test
    fun macScreenSharingMustBeSwitchedOn() {
        val off = probe(os = "macos", server = "macos-screen-sharing")
        val on = probe(os = "macos", server = "macos-screen-sharing", running = true)
        assertFalse(ComputerSetupState(probe = off).machineReady)
        assertTrue(ComputerSetupState(probe = on).machineReady)
    }

    @Test
    fun macNeedsItsAccountAndBothGrants() {
        val mac = probe(os = "macos", server = "macos-screen-sharing", running = true)
        assertFalse(ComputerSetupState(probe = mac).ready)
        assertFalse(ComputerSetupState(probe = mac, macAccount = "ekk").ready)
        assertFalse(ComputerSetupState(probe = mac, macAccount = "ekk", permissions = ComputerPermissions(true, false)).ready)
        assertFalse(ComputerSetupState(probe = mac, macAccount = "ekk", permissions = ComputerPermissions(true, true, directCaptureReady = false)).ready)
        assertTrue(ComputerSetupState(probe = mac, macAccount = "ekk", permissions = ComputerPermissions(true, true)).ready)
        assertFalse(ComputerSetupState(probe = mac, permissions = ComputerPermissions(true, true)).ready)
    }

    @Test
    fun parseComputerPermissionsHandlesDirectCaptureConsent() {
        val json = kotlinx.serialization.json.Json
        fun parse(text: String) = me.ayuilos.miffan.data.ai.computer.parseComputerPermissions(
            json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject,
        )

        // Older driver without direct_capture_status.
        assertTrue(parse("""{"accessibility":true,"screen_recording":true}""").complete)
        // macOS 27 / cua-driver 0.77.0 before `permissions grant` (observed on pad).
        val unverified = parse("""{"accessibility":true,"screen_recording":true,"direct_capture_status":"not_checked"}""")
        assertTrue(unverified.baseGranted)
        assertFalse(unverified.directCaptureReady)
        assertFalse(unverified.complete)
        // Verified earlier via `permissions grant` (observed on local Mac).
        val verified = parse("""{"accessibility":true,"screen_recording":true,"direct_capture_status":"not_checked","direct_capture_verification":{"bundle_id":"com.trycua.driver"}}""")
        assertTrue(verified.complete)
        // Live probe returned ready without verification file.
        val ready = parse("""{"accessibility":true,"screen_recording":true,"direct_capture_status":"ready"}""")
        assertTrue(ready.complete)
        // Explicit failure status or verification error overrides a stale verification object.
        val failed = parse("""{"accessibility":true,"screen_recording":true,"direct_capture_status":"probe_failed","direct_capture_verification":{"bundle_id":"com.trycua.driver","verified_at":"2026-12-07T00:00:00Z"}}""")
        assertFalse(failed.directCaptureReady)
        assertFalse(failed.complete)
        val errored = parse("""{"accessibility":true,"screen_recording":true,"direct_capture_status":"not_checked","direct_capture_verification":{"bundle_id":"com.trycua.driver","verified_at":"2026-12-07T00:00:00Z"},"direct_capture_verification_error":"corrupt"}""")
        assertFalse(errored.directCaptureReady)
        // Non-primitive fields never throw.
        val weird = parse("""{"accessibility":[],"screen_recording":{},"direct_capture_status":{}}""")
        assertFalse(weird.accessibility)
        assertFalse(weird.screenRecording)
        assertTrue(weird.directCaptureReady)
        // Structured direct_capture_consent_required error code is detected even without prose.
        val structuredRefusal = io.modelcontextprotocol.kotlin.sdk.types.CallToolResult(
            content = listOf(io.modelcontextprotocol.kotlin.sdk.types.TextContent("skipped")),
            isError = true,
            structuredContent = kotlinx.serialization.json.buildJsonObject {
                put("code", kotlinx.serialization.json.JsonPrimitive("direct_capture_consent_required"))
            },
        )
        assertTrue(structuredRefusal.isDirectCaptureConsentRequired())
    }

    @Test
    fun systemComesFromTheFoundComputerUntilTheProbeSaysOtherwise() {
        val target = SetupTarget("box", "10.0.0.2", 22, me.ayuilos.miffan.data.remote.NearbySystem.WINDOWS)
        assertTrue(ComputerSetupState(target = target).isWindows)
        assertFalse(ComputerSetupState(target = target, probe = probe()).isWindows)
    }
}
