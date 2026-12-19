package me.ayuilos.miffan.data.ai.computer

import android.util.Base64
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.ayuilos.miffan.data.repository.LeasedRemote
import me.ayuilos.miffan.data.repository.RemoteScreenRepository

private const val TAG = "RemoteComputer"
private const val START_SESSION = "start_session"
/** cua-driver tools that only read the desktop (get_desktop_state, list_windows, verify_state…). */
private val OBSERVING_PREFIXES = listOf("get_", "list_", "check_", "verify_", "health_", "history_", "parse_", "zoom")

/** macOS privacy grants cua-driver needs to read and operate the desktop. */
data class ComputerPermissions(
    val accessibility: Boolean,
    val screenRecording: Boolean,
    /** True once macOS direct ScreenCaptureKit capture is verified, or when the driver omits it. */
    val directCaptureReady: Boolean = true,
    /** Timestamp reported by `direct_capture_verification.verified_at`, when present. */
    val verifiedAt: String? = null,
) {
    val baseGranted: Boolean get() = accessibility && screenRecording
    val complete: Boolean get() = baseGranted && directCaptureReady
}

/** Raised by cua-driver when macOS has not yet granted one-time direct screen capture consent. */
class DirectCaptureConsentRequiredException(message: String) : IllegalStateException(message)

internal fun parseComputerPermissions(report: JsonObject): ComputerPermissions {
    val directStatus = (report["direct_capture_status"] as? JsonPrimitive)?.contentOrNull
    val verification = report["direct_capture_verification"] as? JsonObject
    val verifiedAt = (verification?.get("verified_at") as? JsonPrimitive)?.contentOrNull
    val hasVerificationError = report["direct_capture_verification_error"]?.let { it !is JsonNull } == true
    return ComputerPermissions(
        accessibility = (report["accessibility"] as? JsonPrimitive)?.booleanOrNull == true,
        screenRecording = (report["screen_recording"] as? JsonPrimitive)?.booleanOrNull == true,
        directCaptureReady = directStatus == null ||
            directStatus == "ready" ||
            (directStatus == "not_checked" && verification != null && !hasVerificationError),
        verifiedAt = verifiedAt,
    )
}

/**
 * One cua-driver MCP connection per remote workspace, running `cua-driver mcp` inside the remote
 * graphical session over the workspace's SSH lease. Connections are opened on first use,
 * replaced when they die, and closed after [idleMillis] without calls.
 */
class RemoteComputerRegistry(
    private val screens: RemoteScreenRepository,
    private val scope: CoroutineScope,
    private val idleMillis: Long = 10 * 60_000L,
) {
    /** What a connected cua-driver offers; cached for the life of the connection. */
    class Capabilities(
        val hostId: String,
        val tools: List<McpTool>,
        /** cua-driver's own SKILL.md, when the driver serves its skill as MCP resources. */
        val guide: String?,
        val resources: List<String>,
        val windows: Boolean = false,
        /** Who drives this desktop is arbitrated under this key: [hostId], or a Space's own key. */
        val controlKey: String = hostId,
    )

    private class Connection(
        val workspaceId: String,
        val handle: java.io.Closeable,
        /** Whether the transport underneath still stands; a Space's HTTP endpoint only finds out by failing. */
        private val transportAlive: () -> Boolean,
        val client: Client,
        /** A cua-driver session label unique to this connection (labels are daemon-global on macOS). */
        val label: String,
        val capabilities: Capabilities,
    ) {
        @Volatile var lastUsed = System.currentTimeMillis()
        @Volatile var failed = false
        val alive: Boolean get() = !failed && transportAlive()
        /** Older drivers have no start_session; their sessions never end on their own. */
        val canStartSession: Boolean get() = capabilities.tools.any { it.name == START_SESSION }
    }

    private val lock = Mutex()
    private val connections = mutableMapOf<String, Connection>()

    init {
        scope.launch {
            while (true) {
                delay(60_000)
                val expired = lock.withLock {
                    val now = System.currentTimeMillis()
                    connections.values.filter { now - it.lastUsed > idleMillis || !it.alive }
                        .onEach { connections.remove(it.workspaceId) }
                }
                expired.forEach { close(it) }
            }
        }
    }

    suspend fun capabilities(workspaceId: String): Capabilities = connection(workspaceId).capabilities

    /**
     * Calls a cua-driver tool with this connection's session label. A connection that died is
     * replaced once; a call that already reached the remote side is never replayed, except one the
     * driver refused because the session had ended: it acted on nothing, so it runs again once the
     * session is started again.
     */
    suspend fun call(workspaceId: String, name: String, arguments: JsonObject): CallToolResult {
        val current = connection(workspaceId)
        val result = try { callOnce(current, name, arguments) } finally { noteAction(current, name) }
        if (name == START_SESSION || !result.sessionEnded() || !current.canStartSession) return result
        Log.i(TAG, "cua-driver session ${current.label} had ended; starting it again for $name")
        val started = callOnce(current, START_SESSION, JsonObject(emptyMap()))
        return if (started.isError == true) result else callOnce(current, name, arguments)
    }

    /**
     * A call that may change the host's desktop wakes a screen of it that stopped refreshing (a still
     * screen through a relay). Reading tools and a partner's own computer (a Space) do not.
     */
    private fun noteAction(current: Connection, name: String) {
        if (current.capabilities.controlKey != current.capabilities.hostId) return
        if (OBSERVING_PREFIXES.any(name::startsWith) || name == START_SESSION) return
        runCatching { screens.noteComputerAction(current.capabilities.hostId) }
    }

    /**
     * Makes sure this workspace's driver session can take calls, starting it again if the driver
     * ended it (it ends idle sessions, and later calls never revive them). Returns the session label.
     */
    suspend fun ensureSession(workspaceId: String): String {
        val current = connection(workspaceId)
        if (current.canStartSession) {
            val result = callOnce(current, START_SESSION, JsonObject(emptyMap()))
            check(result.isError != true) { result.errorText() }
        }
        return current.label
    }

    private suspend fun callOnce(current: Connection, name: String, arguments: JsonObject): CallToolResult {
        current.lastUsed = System.currentTimeMillis()
        val started = current.lastUsed
        val supportsSession = current.capabilities.tools.firstOrNull { it.name == name }
            ?.inputSchema?.properties?.containsKey("session") == true
        val withSession = if (supportsSession) JsonObject(arguments + ("session" to JsonPrimitive(current.label))) else arguments
        return try {
            current.client.callTool(
                request = CallToolRequest(params = CallToolRequestParams(name = name, arguments = withSession)),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (error: java.io.IOException) {
            // The next call connects again; this one may have reached the driver, so it is not replayed.
            current.failed = true
            throw error
        }.also {
            current.lastUsed = System.currentTimeMillis()
            // Durations per call tell a slow driver apart from a slow model when a task drags.
            Log.i(TAG, "$name took ${current.lastUsed - started} ms${if (it.isError == true) " (error)" else ""}")
        }
    }


    /** Reads one of cua-driver's skill resources (e.g. `skill://cua-driver/WORKFLOW.md`). */
    suspend fun readResource(workspaceId: String, uri: String): String {
        val current = connection(workspaceId)
        current.lastUsed = System.currentTimeMillis()
        return readText(current.client, uri)
    }

    /**
     * The remote cua-driver daemon's macOS grants (read-only); call it only for a Mac (Linux
     * drivers answer with fields that do not apply). Null when the driver has no such check.
     * macOS permission prompts must be raised outside MCP via [RemoteScreenRepository.requestMacPermissions].
     */
    suspend fun permissions(workspaceId: String, prompt: Boolean = false): ComputerPermissions? {
        if (capabilities(workspaceId).tools.none { it.name == "check_permissions" }) return null
        val result = call(workspaceId, "check_permissions", buildJsonObject {
            put("prompt", prompt)
            if (prompt) put("probe_direct_capture", false)
        })
        check(result.isError != true) { result.errorText() }
        val report = result.structuredContent ?: result.content.filterIsInstance<TextContent>()
            .firstNotNullOfOrNull { runCatching { Json.parseToJsonElement(it.text).jsonObject }.getOrNull() }
            ?: error("cua-driver returned no permission report")
        return parseComputerPermissions(report)
    }

    /**
     * A read-only screenshot of the whole desktop through cua-driver, proving the partner can
     * see the screen. Null when the driver returned no image.
     */
    suspend fun desktopScreenshot(workspaceId: String): ByteArray? {
        val result = call(workspaceId, "get_desktop_state", buildJsonObject { put("max_image_dimension", 1280) })
        if (result.isError == true) {
            val text = result.errorText()
            if (result.isDirectCaptureConsentRequired()) throw DirectCaptureConsentRequiredException(text)
            error(text)
        }
        return result.content.filterIsInstance<ImageContent>().lastOrNull()
            ?.let { Base64.decode(it.data, Base64.DEFAULT) }
    }

    suspend fun closeWorkspace(workspaceId: String) {
        val removed = lock.withLock { connections.remove(workspaceId) }
        removed?.let { close(it) }
    }

    private suspend fun connection(workspaceId: String): Connection = lock.withLock {
        connections[workspaceId]?.takeIf { it.alive }?.let { return@withLock it }
        connections.remove(workspaceId)?.let { close(it) }
        open(workspaceId).also { connections[workspaceId] = it }
    }

    private suspend fun open(workspaceId: String): Connection {
        val hostId = requireNotNull(screens.hostIdOf(workspaceId)) { "Not a remote workspace" }
        if (screens.isSpace(workspaceId)) return openSpace(workspaceId, hostId)
        val handle = screens.openCuaProcess(workspaceId)
        val client = Client(clientInfo = Implementation(name = "miffan", version = "1.0"))
        try {
            val stream = handle.value
            val transport = StdioClientTransport(
                input = stream.input.asSource().buffered(),
                output = stream.output.asSink().buffered(),
                error = stream.errors?.asSource()?.buffered(),
            )
            withTimeout(30.seconds) { client.connect(transport) }
            val tools = client.listTools().tools
            val resources = runCatching { client.listResources().resources.map { it.uri } }.getOrDefault(emptyList())
            val guide = buildGuide(client, resources)
            val label = "miffan-" + UUID.randomUUID().toString().take(8)
            Log.i(TAG, "cua-driver connected for $workspaceId: ${tools.size} tools, guide=${guide?.length}")
            return Connection(workspaceId, handle, { handle.value.isConnected }, client, label,
                Capabilities(hostId, tools, guide, resources, stream.platform == me.rerere.workspace.RemotePlatform.WINDOWS))
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { handle.close() }
            }
            throw error
        }
    }

    /**
     * A partner's own computer: the cua-driver already running in the Space, over streamable HTTP on its
     * port, through the host's SSH session. Its desktop is its own, so control is arbitrated per Space.
     */
    private suspend fun openSpace(workspaceId: String, hostId: String): Connection {
        val handle = screens.openSpaceDriver(workspaceId)
        val http = HttpClient(OkHttp) {
            engine { preconfigured = handle.value.http }
            install(SSE)
        }
        val client = Client(clientInfo = Implementation(name = "miffan", version = "1.0"))
        try {
            withTimeout(30.seconds) { client.connect(StreamableHttpClientTransport(http, handle.value.url)) }
            val tools = client.listTools().tools
            val resources = runCatching { client.listResources().resources.map { it.uri } }.getOrDefault(emptyList())
            val guide = buildGuide(client, resources)
            val label = "miffan-" + UUID.randomUUID().toString().take(8)
            Log.i(TAG, "Space cua-driver connected for $workspaceId: ${tools.size} tools, guide=${guide?.length}")
            val closeable = java.io.Closeable { runCatching { http.close() }; handle.close() }
            return Connection(workspaceId, closeable, { true }, client, label,
                Capabilities(hostId, tools, guide, resources, controlKey = me.ayuilos.miffan.data.repository.spaceControlKey(workspaceId)))
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { client.close() }
                runCatching { http.close() }
                runCatching { handle.close() }
            }
            throw error
        }
    }

    /** SKILL.md goes into the system prompt; other guides are read on demand. Older drivers serve none. */
    private suspend fun buildGuide(client: Client, resources: List<String>): String? =
        resources.firstOrNull { it.endsWith("/SKILL.md") }?.let { readText(client, it) }

    private suspend fun readText(client: Client, uri: String): String =
        client.readResource(ReadResourceRequest(ReadResourceRequestParams(uri = uri)))
            .contents.filterIsInstance<TextResourceContents>().joinToString("\n") { it.text }

    private suspend fun close(connection: Connection) = withContext(NonCancellable) {
        runCatching { connection.client.callTool(name = "end_session", arguments = mapOf("session" to connection.label)) }
        runCatching { connection.client.close() }
        runCatching { connection.handle.close() }
    }
}

private fun CallToolResult.errorText() =
    content.filterIsInstance<TextContent>().joinToString("\n") { it.text }.ifBlank { "cua-driver error" }

/** True when cua-driver skipped a macOS screenshot because direct capture consent has not been granted yet. */
internal fun CallToolResult.isDirectCaptureConsentRequired(): Boolean {
    if (isError != true) return false
    val code = (structuredContent?.get("code") as? JsonPrimitive)?.contentOrNull
    if (code == "direct_capture_consent_required") return true
    return "direct_capture_consent_required" in errorText()
}

/** The driver's refusal for a session that ended; it names start_session as the way back. */
internal fun CallToolResult.sessionEnded(): Boolean {
    if (isError != true) return false
    val code = (structuredContent?.get("code") as? JsonPrimitive)?.contentOrNull
    if (code != null && code.contains("session") && code.contains("end")) return true
    val text = errorText()
    return "has ended" in text && START_SESSION in text
}
