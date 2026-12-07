package me.ayuilos.miffan.di

import android.content.Context
import me.ayuilos.miffan.AppScope
import kotlinx.coroutines.flow.first
import me.ayuilos.miffan.data.files.FileFolders
import me.ayuilos.miffan.data.files.FilesManager
import me.ayuilos.miffan.data.files.SkillManager
import me.ayuilos.miffan.data.extensions.ExtensionManagementService
import me.ayuilos.miffan.data.repository.AssistantRemover
import me.ayuilos.miffan.data.repository.ConversationRepository
import me.ayuilos.miffan.data.repository.CuaSpaceSessions
import me.ayuilos.miffan.data.repository.FavoriteRepository
import me.ayuilos.miffan.data.repository.FolderRepository
import me.ayuilos.miffan.data.repository.FilesRepository
import me.ayuilos.miffan.data.repository.GenMediaRepository
import me.ayuilos.miffan.data.repository.MemoryRepository
import me.ayuilos.miffan.data.repository.ModelCatalogRepository
import me.ayuilos.miffan.data.repository.RemoteSunshineUnpair
import me.ayuilos.miffan.data.repository.WorkspaceRepository
import me.ayuilos.miffan.data.thread.ChatOrganizationMigration
import me.ayuilos.miffan.data.thread.ThreadListState
import me.ayuilos.miffan.data.thread.ThreadRepository
import me.ayuilos.miffan.data.db.AppDatabase
import me.ayuilos.miffan.data.revision.AssistantRevisionRecorder
import me.ayuilos.miffan.data.revision.RevisionRepository
import me.ayuilos.miffan.data.revision.RevisionStore
import me.ayuilos.miffan.data.revision.RoomRevisionStore
import me.ayuilos.miffan.data.repository.WorkspaceNetworkBroker
import me.ayuilos.miffan.data.repository.RemoteHostCredentialStore
import me.ayuilos.miffan.data.repository.RemoteScreenCredentialStore
import me.ayuilos.miffan.data.repository.RemoteScreenRepository
import me.ayuilos.miffan.data.repository.SshKeyCredentialStore
import me.ayuilos.miffan.data.remote.NearbyComputerDiscovery
import me.rerere.workspace.AndroidPageSize
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.NativeSshWorkspaceTransport
import org.koin.dsl.module
import java.io.File

val repositoryModule = module {
    single { me.ayuilos.miffan.data.audit.AuditRepository(get<AppDatabase>().auditDao(), get(), get()) }

    single { ModelCatalogRepository(get<Context>(), get(), get<AppScope>()) }

    single {
        ConversationRepository(get(), get(), get(), get(), get(), get())
    }

    single {
        FolderRepository(get(), get())
    }

    single {
        AssistantRemover(get(), get(), get(), get(), get(),
            removePartnerChats = { id -> get<me.ayuilos.miffan.data.partner.DefaultPartnerChatService>().removeAssistant(id) },
            deleteSpace = { workspaceId -> get<me.ayuilos.miffan.data.ai.computer.PartnerSpaces>().delete(workspaceId) })
    }

    single { ThreadRepository(get()) }

    single { ThreadListState(get()) }

    single(createdAtStart = true) {
        ChatOrganizationMigration(get(), get(), { get<me.ayuilos.miffan.data.partner.PartnerChatStore>().ids() }).also { it.start(get<AppScope>()) }
    }

    single {
        MemoryRepository(get(), get())
    }

    single<RevisionStore> {
        val database: AppDatabase = get()
        RoomRevisionStore(database, database.revisionDao())
    }

    single { RevisionRepository(get()) }

    single { AssistantRevisionRecorder(get()) }
    single<me.ayuilos.miffan.data.appsettings.AppearanceStore> { me.ayuilos.miffan.data.appsettings.AppearancePrefs(get()) }
    single {
        me.ayuilos.miffan.data.revision.AiServicesRevisionRecorder(get(), get<me.ayuilos.miffan.data.appsettings.AppearanceStore>()).also { recorder ->
            val koin = getKoin()
            recorder.watchAppearance(get<me.ayuilos.miffan.AppScope>()) {
                runCatching { koin.get<me.ayuilos.miffan.data.datastore.SettingsStore>().settingsFlow.value }.getOrNull()
            }
        }
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                hostPageSizeBytes = AndroidPageSize.currentBytes(),
            ),
            // 这些应用目录仅允许专用文件工具读取，绝不作为可写 PRoot bind mount 暴露。
            // tool_outputs 进一步按 workspace root 分区，避免工作区之间读取彼此的结果。
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                    exposeToShell = false,
                    writableByTools = false,
                    workspaceScoped = true,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                    exposeToShell = false,
                    writableByTools = false,
                ),
            ),
        )
    }

    single {
        RootfsInstaller(
            manager = get(),
            hostPageSizeBytes = AndroidPageSize.currentBytes(),
        )
    }

    single { WorkspaceNetworkBroker() }

    single { RemoteHostCredentialStore(get()) }

    single { NearbyComputerDiscovery(get()) }

    single { SshKeyCredentialStore(get()) }

    single { RemoteScreenCredentialStore(get()) }

    single { NativeSshWorkspaceTransport }
    single {
        me.ayuilos.miffan.data.repository.relay.CronetRelayStreamTransport(
            context = get<android.content.Context>(),
            okHttpClient = get(),
        )
    }
    single {
        me.rerere.workspace.relay.RelayClient(
            infoStore = me.ayuilos.miffan.data.repository.relay.RelayInfoPrefsStore(get<android.content.Context>()),
            streamTransport = get<me.ayuilos.miffan.data.repository.relay.CronetRelayStreamTransport>(),
        )
    }
    single {
        me.ayuilos.miffan.data.repository.relay.RelayAccess(
            get(),
            me.ayuilos.miffan.data.repository.relay.RelayDeviceKeyStore(),
            me.ayuilos.miffan.data.repository.relay.RelayNetworkKey(get()),
        )
    }

    single {
        WorkspaceRepository(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get<android.content.Context>().resources, RemoteSunshineUnpair(get()),
            CuaSpaceSessions(get<android.content.Context>().assets), get())
    }
    single {
        me.ayuilos.miffan.data.repository.WorkspaceFileTransferManager(get(), get(), get<AppScope>())
    }

    single {
        me.ayuilos.miffan.data.repository.relay.RemoteRelaySetup(get(), get(), get(),
            me.ayuilos.miffan.data.repository.RemoteMiffanHelper(get<android.content.Context>().assets))
    }
    single {
        val workspaces: WorkspaceRepository = get()
        val setup: me.ayuilos.miffan.data.repository.relay.RemoteRelaySetup = get()
        me.ayuilos.miffan.data.repository.relay.RelayConnectorUpdates(
            workspaces.directConnectionsWithRelay,
            workspaceOf = { hostId ->
                workspaces.listFlow().first().firstOrNull { it.isRemote && !it.isSpace && it.remoteHostId == hostId }?.id
            },
            upgrade = setup::upgradeConnector,
            scope = get<AppScope>(),
        )
    }
    single { RemoteScreenRepository(get(), get(), get(), get(), get<android.content.Context>().assets, get()) }
    single { me.ayuilos.miffan.data.remotetask.RemoteTaskRepository(get(), get(), get(), get(), get(), get<android.content.Context>().assets) }
    single { me.ayuilos.miffan.data.remotetask.RemoteTaskDelivery(get(), get(), get(), threads = { getKoin().get() }) }

    single {
        val audit: me.ayuilos.miffan.data.audit.AuditRepository = get()
        me.ayuilos.miffan.data.ai.computer.RemoteComputerControl(audit::recordScreen)
    }

    single { me.ayuilos.miffan.data.ai.computer.RemoteComputerRegistry(get(), get<AppScope>()) }
    single { me.ayuilos.miffan.data.ai.computer.PartnerComputers(get(), get(), get()) }
    single { me.ayuilos.miffan.data.ai.computer.PartnerSpaces(get(), get(), get<AppScope>(),
        me.ayuilos.miffan.data.ai.computer.SpaceFileLog(File(get<Context>().filesDir, "space-file-log")), get()) }
    single { me.ayuilos.miffan.data.ai.computer.PartnerSpaceSetup(get(), get(), get(), get<android.content.Context>().resources) }
    single { me.ayuilos.miffan.data.ai.computer.ComputerStatusStore(get()) }
    single { me.ayuilos.miffan.data.ai.computer.ComputerSnapshots(get()) }
    single {
        me.ayuilos.miffan.data.ai.computer.CuaUpdates(get(), get<AppScope>(), get(), get(), get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get())
    }

    single {
        SkillManager(get(), get(), get())
    }

    single {
        ExtensionManagementService(get(), get())
    }
}
