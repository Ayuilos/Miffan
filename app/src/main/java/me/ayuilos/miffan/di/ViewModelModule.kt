package me.ayuilos.miffan.di

import me.ayuilos.miffan.ui.im.ImSearchVM
import me.ayuilos.miffan.ui.im.ImDiscoverVM
import me.ayuilos.miffan.ui.im.ImDrawVM
import me.ayuilos.miffan.ui.im.ImMemoryVM
import me.ayuilos.miffan.ui.im.ImRevisionVM
import me.ayuilos.miffan.ui.im.ImPartnerVM
import me.ayuilos.miffan.ui.im.computer.ComputerSetupVM
import me.ayuilos.miffan.ui.im.ImHomeVM
import me.ayuilos.miffan.ui.im.welcome.ImWelcomeVM
import me.ayuilos.miffan.ui.im.thread.AgentThreadVM
import me.ayuilos.miffan.ui.pages.assistant.AssistantVM
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantDetailVM
import me.ayuilos.miffan.ui.pages.backup.BackupVM
import me.ayuilos.miffan.ui.pages.chat.ChatDrawerVM
import me.ayuilos.miffan.ui.pages.chat.ChatVM
import me.ayuilos.miffan.ui.pages.debug.DebugVM
import me.ayuilos.miffan.ui.pages.favorite.FavoriteVM
import me.ayuilos.miffan.ui.pages.search.SearchVM
import me.ayuilos.miffan.ui.pages.history.HistoryVM
import me.ayuilos.miffan.ui.pages.stats.StatsVM
import me.ayuilos.miffan.ui.pages.imggen.ImgGenVM
import me.ayuilos.miffan.ui.pages.extensions.PromptVM
import me.ayuilos.miffan.ui.pages.extensions.QuickMessagesVM
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceDetailVM
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.RemoteScreenVM
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceVM
import me.ayuilos.miffan.ui.pages.setting.SettingVM
import me.ayuilos.miffan.ui.pages.share.handler.ShareHandlerVM
import me.ayuilos.miffan.ui.pages.translator.TranslatorVM
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import me.ayuilos.miffan.ui.pages.update.UpdateVM
import org.koin.dsl.module

val viewModelModule = module {
    viewModel<ChatVM> { params ->
        ChatVM(
            id = params.get(),
            context = get(),
            settingsStore = get(),
            conversationRepo = get(),
            chatService = get(),
            updateChecker = get(),
            analytics = get(),
            filesManager = get(),
            favoriteRepository = get(),
        )
    }
    viewModelOf(::ChatDrawerVM)
    viewModelOf(::ImHomeVM)
    viewModelOf(::UpdateVM)
    viewModelOf(::ImWelcomeVM)
    viewModelOf(::ImSearchVM)
    viewModel<ImMemoryVM> { params -> ImMemoryVM(params.get(), get(), get(), get(), get()) }
    viewModel<ImRevisionVM> { params -> ImRevisionVM(params.get(), params.get(), get(), get(), get()) }
    viewModel<ComputerSetupVM> { params -> ComputerSetupVM(params.get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel<ImPartnerVM> { params -> ImPartnerVM(params.get(), get(), get(), get(), get()) }
    viewModel<me.ayuilos.miffan.ui.im.PartnerChatVM> { params ->
        me.ayuilos.miffan.ui.im.PartnerChatVM(chatId = params.get(), settingsStore = get(), service = get(), listState = get())
    }
    viewModel<AgentThreadVM> { params ->
        AgentThreadVM(
            assistantId = params.get(),
            settingsStore = get(),
            threadRepository = get(),
            noticeSource = get(),
            chatService = get(),
            threadService = get(),
            revisionService = get(),
            listState = get(),
            favoriteRepository = get(),
            partnerChatService = get(),
        )
    }
    viewModelOf(::SettingVM)
    viewModelOf(::DebugVM)
    viewModelOf(::HistoryVM)
    viewModelOf(::AssistantVM)
    viewModel<AssistantDetailVM> {
        AssistantDetailVM(
            id = it.get(),
            settingsStore = get(),
            memoryRepository = get(),
            filesManager = get(),
            workspaceRepository = get(),
        )
    }
    viewModelOf(::TranslatorVM)
    viewModel<ShareHandlerVM> {
        ShareHandlerVM(
            text = it.get(),
            settingsStore = get(),
        )
    }
    viewModelOf(::BackupVM)
    viewModelOf(::ImgGenVM)
    viewModelOf(::PromptVM)
    viewModelOf(::QuickMessagesVM)
    viewModelOf(::WorkspaceVM)
    viewModel<WorkspaceDetailVM> {
        WorkspaceDetailVM(
            args = it.get(),
            repository = get(),
            skillManager = get(),
            workspaceStrings = get<android.content.Context>().resources,
            transferManager = get(),
        )
    }
    viewModel<RemoteScreenVM> {
        RemoteScreenVM(args = it.get(), repository = get(), workspaces = get(), control = get(), context = get())
    }
    viewModelOf(::FavoriteVM)
    viewModelOf(::ImDiscoverVM)
    viewModelOf(::ImDrawVM)
    viewModelOf(::SearchVM)
    viewModelOf(::StatsVM)
}
