package me.ayuilos.miffan

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import me.ayuilos.miffan.ui.pages.chat.ProfessionalChatRoute
import me.ayuilos.miffan.ui.pages.chat.professionalStartupDestination
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import java.io.File
import me.ayuilos.miffan.data.repository.WorkspaceRepository
import me.ayuilos.miffan.ui.components.richtext.WorkspaceImageFetcher
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import kotlinx.serialization.Serializable
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.datastore.isNotConfigured
import me.ayuilos.miffan.data.onboarding.OnboardingStage
import me.ayuilos.miffan.data.onboarding.onboardingStage
import me.ayuilos.miffan.data.db.DatabaseMigrationTracker
import me.ayuilos.miffan.data.db.MigrationState
import me.ayuilos.miffan.data.event.AppEvent
import me.ayuilos.miffan.data.event.AppEventBus
import me.ayuilos.miffan.data.model.isImMode
import me.ayuilos.miffan.ui.activity.SafeModeActivity
import me.ayuilos.miffan.ui.components.ui.TTSController
import me.ayuilos.miffan.ui.components.ui.AppStartupLoading
import me.ayuilos.miffan.ui.components.ui.WhaleThemeDiscoveryHost
import me.ayuilos.miffan.ui.components.ui.WorkspaceDiscoveryHost
import androidx.compose.runtime.saveable.rememberSaveable
import me.ayuilos.miffan.ui.context.LocalASRState
import me.ayuilos.miffan.ui.context.LocalNavController
import me.ayuilos.miffan.ui.context.LocalSettings
import me.ayuilos.miffan.ui.context.LocalSharedTransitionScope
import me.ayuilos.miffan.ui.context.SharedElementScope
import me.ayuilos.miffan.ui.context.LocalTTSState
import me.ayuilos.miffan.ui.context.LocalToaster
import me.ayuilos.miffan.ui.context.Navigator
import me.ayuilos.miffan.ui.hooks.readBooleanPreference
import me.ayuilos.miffan.ui.hooks.readStringPreference
import me.ayuilos.miffan.ui.hooks.rememberCurrentColorMode
import me.ayuilos.miffan.ui.hooks.rememberCustomAsrState
import me.ayuilos.miffan.ui.hooks.rememberCustomTtsState
import me.ayuilos.miffan.ui.im.welcome.ImWelcomePage
import me.ayuilos.miffan.ui.im.ImMemoryPage
import me.ayuilos.miffan.ui.im.ImAiServicePage
import me.ayuilos.miffan.ui.im.ImApprovalHistoryPage
import me.ayuilos.miffan.ui.im.ImChatBackgroundPage
import me.ayuilos.miffan.ui.im.ImRevisionHistoryPage
import me.ayuilos.miffan.ui.im.ImPartnerProfilePage
import me.ayuilos.miffan.ui.im.ImAddPartnerPage
import me.ayuilos.miffan.ui.im.ImAppearancePage
import me.ayuilos.miffan.ui.im.ImBackupPage
import me.ayuilos.miffan.ui.im.ImDrawPage
import me.ayuilos.miffan.ui.im.ImFavoritesPage
import me.ayuilos.miffan.ui.im.ImTranslatePage
import me.ayuilos.miffan.ui.im.ImNotificationsPage
import me.ayuilos.miffan.ui.im.ImReadAloudPage
import me.ayuilos.miffan.ui.pages.update.UpdatePage
import me.ayuilos.miffan.ui.pages.update.UpdateSettingsPage
import me.ayuilos.miffan.ui.im.ImPartnerEditPage
import me.ayuilos.miffan.ui.im.computer.PartnerComputerPage
import me.ayuilos.miffan.ui.im.ImChatRedirect
import me.ayuilos.miffan.ui.im.ImHomePage
import me.ayuilos.miffan.ui.im.InterfaceModeChoiceHost
import me.ayuilos.miffan.ui.im.navigateHome
import me.ayuilos.miffan.ui.im.openFreshChat
import me.ayuilos.miffan.ui.im.thread.AgentThreadPage
import me.ayuilos.miffan.ui.im.computer.PartnerScreenPage
import me.ayuilos.miffan.ui.im.computer.PartnerSpaceFilesPage
import me.ayuilos.miffan.ui.im.computer.ComputerDetailPage
import me.ayuilos.miffan.ui.im.computer.ComputerScreenPage
import me.ayuilos.miffan.ui.im.computer.ComputerSetupArgs
import me.ayuilos.miffan.ui.im.computer.ComputerSetupPage
import me.ayuilos.miffan.ui.im.computer.ComputersPage
import me.ayuilos.miffan.ui.pages.assistant.AssistantPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantBasicPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantDetailPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantExtensionsPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantLocalToolPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantMcpPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantMemoryPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantPromptPage
import me.ayuilos.miffan.ui.pages.assistant.detail.AssistantRequestPage
import me.ayuilos.miffan.ui.pages.backup.BackupPage
import me.ayuilos.miffan.ui.pages.chat.ChatPage
import me.ayuilos.miffan.ui.pages.debug.DebugPage
import me.ayuilos.miffan.ui.pages.extensions.ExtensionsPage
import me.ayuilos.miffan.ui.pages.extensions.PromptPage
import me.ayuilos.miffan.ui.pages.extensions.QuickMessagesPage
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspacePage
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceDetailPage
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceFileEditorPage
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceFilePreviewPage
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.RemoteScreenArgs
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.RemoteScreenPage
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.RemoteScreenVM
import me.ayuilos.miffan.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.workspace.WorkspaceStorageArea
import me.ayuilos.miffan.ui.pages.favorite.FavoritePage
import me.ayuilos.miffan.ui.pages.history.HistoryPage
import me.ayuilos.miffan.ui.pages.imggen.ImageGenPage
import me.ayuilos.miffan.ui.pages.log.LogPage
import me.ayuilos.miffan.ui.pages.search.SearchPage
import me.ayuilos.miffan.ui.pages.setting.SettingAboutPage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesPage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesThemePage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesNotificationPage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesGeneralPage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesNetworkPage
import me.ayuilos.miffan.ui.pages.setting.SettingPreferencesUIPage
import me.ayuilos.miffan.ui.pages.setting.SettingThemePage
import me.ayuilos.miffan.ui.pages.setting.SettingFilesPage
import me.ayuilos.miffan.ui.pages.setting.SettingMcpPage
import me.ayuilos.miffan.ui.pages.setting.SettingModelPage
import me.ayuilos.miffan.ui.pages.setting.SettingPage
import me.ayuilos.miffan.ui.pages.setting.SettingProviderDetailPage
import me.ayuilos.miffan.ui.pages.setting.SettingProviderPage
import me.ayuilos.miffan.ui.pages.setting.SettingSearchDetailPage
import me.ayuilos.miffan.ui.pages.setting.SettingSearchPage
import me.ayuilos.miffan.ui.pages.setting.SettingSpeechPage
import me.ayuilos.miffan.ui.pages.setting.SettingWebPage
import me.ayuilos.miffan.ui.pages.share.handler.ShareHandlerPage
import me.ayuilos.miffan.ui.pages.stats.StatsPage
import me.ayuilos.miffan.ui.pages.translator.TranslatorPage
import me.ayuilos.miffan.ui.pages.webview.WebViewPage
import me.ayuilos.miffan.ui.theme.LocalDarkMode
import me.ayuilos.miffan.ui.theme.MiffanTheme
import me.ayuilos.miffan.utils.CrashHandler
import me.ayuilos.miffan.utils.AppStartupAppearance
import me.ayuilos.miffan.utils.AppStartupAppearanceController
import me.ayuilos.miffan.utils.openUsageAccessSettings
import okhttp3.OkHttpClient
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "RouteActivity"

class RouteActivity : ComponentActivity() {
    private var startupAppearance by mutableStateOf(AppStartupAppearance.MIFFAN_SYSTEM)
    private var normalLauncherEntry by mutableStateOf(false)
    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private val workspaceRepository by inject<WorkspaceRepository>()
    private val workspaceTransferManager by inject<me.ayuilos.miffan.data.repository.WorkspaceFileTransferManager>()
    private var navStack: MutableList<NavKey>? = null

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        normalLauncherEntry = isNormalLauncherEntry(intent)
        startupAppearance = AppStartupAppearanceController.current(this)
        setTheme(startupAppearance.themeRes)
        enableEdgeToEdge()
        disableNavigationBarContrast()
        super.onCreate(savedInstanceState)
        AppStartupAppearanceController.syncCached(this)
        if (CrashHandler.hasCrashed(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        setContent {
            MiffanTheme {
                setSingletonImageLoaderFactory { context ->
                    ImageLoader.Builder(context)
                        .crossfade(true)
                        .components {
                            add(
                                OkHttpNetworkFetcherFactory(
                                    callFactory = { okHttpClient },
                                    cacheStrategy = { CacheControlCacheStrategy() },
                                )
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                add(AnimatedImageDecoder.Factory())
                            } else {
                                add(GifDecoder.Factory())
                            }
                            add(SvgDecoder.Factory(scaleToDensity = true))
                            add(WorkspaceImageFetcher.Factory({ workspaceRepository }, File(context.cacheDir, "workspace-images")))
                        }
                        .build()
                }
                AppRoutes()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        startupAppearance = AppStartupAppearanceController.syncCached(this)
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    @Composable
    private fun ShareHandler(backStack: MutableList<NavKey>) {
        val shareIntent = remember {
            Intent().apply {
                action = intent?.action
                putExtra(Intent.EXTRA_TEXT, intent?.getStringExtra(Intent.EXTRA_TEXT))
                putExtra(Intent.EXTRA_STREAM, intent?.getStringExtra(Intent.EXTRA_STREAM))
                putExtra(Intent.EXTRA_PROCESS_TEXT, intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
            }
        }

        LaunchedEffect(backStack) {
            when (shareIntent.action) {
                Intent.ACTION_SEND -> {
                    val text = shareIntent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                    val imageUri = shareIntent.getStringExtra(Intent.EXTRA_STREAM)
                    backStack.add(Screen.ShareHandler(text, imageUri))
                }

                Intent.ACTION_PROCESS_TEXT -> {
                    val text = shareIntent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString() ?: ""
                    backStack.add(Screen.ShareHandler(text, null))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        normalLauncherEntry = isNormalLauncherEntry(intent)
        workspaceNotificationDestination(intent)?.let { workspaceDest ->
            val top = navStack?.lastOrNull() as? Screen.WorkspaceDetail
            if (top != null && top.id == workspaceDest.id && top.scopeId == workspaceDest.scopeId) {
                val (area, path) = me.ayuilos.miffan.ui.pages.extensions.workspace.workspaceDetailInitialLocation(
                    workspaceDest.area,
                    workspaceDest.path,
                )
                workspaceTransferManager.requestLocate(
                    me.ayuilos.miffan.data.repository.WorkspaceLocateRequest(
                        workspaceId = workspaceDest.id,
                        area = area,
                        directoryPath = path,
                        fileName = workspaceDest.highlightFile,
                        scopeId = workspaceDest.scopeId,
                    ),
                )
            } else {
                navStack?.removeAll {
                    it is Screen.WorkspaceDetail &&
                        it.id == workspaceDest.id &&
                        it.scopeId == workspaceDest.scopeId
                }
                navStack?.add(workspaceDest)
            }
            return
        }
        // Navigate to the chat screen if a conversation ID is provided
        notificationDestination(intent.getStringExtra("chatId"), intent.getStringExtra("conversationId"),
            intent.getStringExtra(me.ayuilos.miffan.data.ai.computer.COMPUTER_STATUS_EXTRA),
            intent.getBooleanExtra(me.ayuilos.miffan.utils.OPEN_UPDATE_EXTRA, false))?.let {
            navStack?.add(it)
        }
    }

    private fun isNormalLauncherEntry(intent: Intent?): Boolean = intent != null &&
        (intent.action == Intent.ACTION_MAIN || intent.action == null) && intent.data == null &&
        !intent.hasExtra("chatId") && !intent.hasExtra("conversationId") &&
        !intent.hasExtra(me.ayuilos.miffan.data.ai.computer.COMPUTER_STATUS_EXTRA) && !intent.hasExtra(Intent.EXTRA_TEXT) &&
        !intent.hasExtra(me.ayuilos.miffan.utils.OPEN_UPDATE_EXTRA) &&
        !intent.hasExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_ID_EXTRA) &&
        !intent.hasExtra(Intent.EXTRA_STREAM)

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val colorMode = rememberCurrentColorMode()
        LaunchedEffect(settings.init, settings.themeId, settings.dynamicColor, colorMode) {
            if (!settings.init) {
                startupAppearance = AppStartupAppearanceController.syncSettings(
                    this@RouteActivity, settings.themeId, settings.dynamicColor,
                )
            }
        }
        if (settings.init) {
            AppStartupLoading(startupAppearance)
            return
        }
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                    is AppEvent.OpenUsageAccessSettings -> this@RouteActivity.openUsageAccessSettings()
                    is AppEvent.McpOAuthCallback -> Unit // 由 McpManager 消费
                    is AppEvent.ChatGenerationUpdate -> Unit // 由 ChatNotificationManager 消费
                    is AppEvent.ChatGenerationEnded -> Unit // 由 ChatNotificationManager 消费
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()

        val requestedStartScreen: Screen = remember {
            notificationDestination(intent.getStringExtra("chatId"), intent.getStringExtra("conversationId"),
            intent.getStringExtra(me.ayuilos.miffan.data.ai.computer.COMPUTER_STATUS_EXTRA))
                ?: if (settings.onboardingStage() != OnboardingStage.NONE) {
                    Screen.Onboarding
                } else if (settings.isImMode) {
                    Screen.Home
                } else {
                    Screen.Chat(
                        id = if (readBooleanPreference("create_new_conversation_on_start", true)) {
                            Uuid.random().toString()
                        } else {
                            readStringPreference("lastConversationId", null) ?: Uuid.random().toString()
                        }
                    )
                }
        }
        val conversations = koinInject<me.ayuilos.miffan.data.db.dao.ConversationDAO>()
        val startScreen by produceState<Screen?>(initialValue = null, requestedStartScreen) {
            value = if (!settings.isImMode && requestedStartScreen is Screen.Chat &&
                notificationDestination(intent.getStringExtra("chatId"), intent.getStringExtra("conversationId"),
            intent.getStringExtra(me.ayuilos.miffan.data.ai.computer.COMPUTER_STATUS_EXTRA)) == null) {
                professionalStartupDestination(requestedStartScreen, conversations)
            } else requestedStartScreen
        }
        val resolvedStartScreen = startScreen
        if (resolvedStartScreen == null) {
            AppStartupLoading(startupAppearance)
            return
        }
        // A cold start from an update or transfer notification opens the target page over the usual
        // first screen, so going back lands somewhere sensible.
        val workspaceLaunchDest = remember { workspaceNotificationDestination(intent) }
        val backStack = when {
            intent.getBooleanExtra(me.ayuilos.miffan.utils.OPEN_UPDATE_EXTRA, false) ->
                rememberNavBackStack(resolvedStartScreen, Screen.Update)
            workspaceLaunchDest != null ->
                rememberNavBackStack(resolvedStartScreen, workspaceLaunchDest)
            else ->
                rememberNavBackStack(resolvedStartScreen)
        }
        // Reserve this launch for the workspace introduction, even after it is dismissed.
        // A user skipping several versions should not receive two promotional dialogs in a row.
        val workspaceIntroductionLaunch = rememberSaveable { !settings.remoteWorkspaceIntroSeen }
        SideEffect { this@RouteActivity.navStack = backStack }

        ShareHandler(backStack)
        val atHome = backStack.lastOrNull().let { it is Screen.Chat || it is Screen.Home }
        // Like the workspace introduction, the shell choice reserves its launch for itself.
        val modeChoiceLaunch = rememberSaveable { settings.interfaceMode.choicePending }

        SharedElementScope(enabled = !settings.isImMode) { sharedTransitionScope ->
            CompositionLocalProvider(
                LocalNavController provides Navigator(backStack),
                LocalSharedTransitionScope provides sharedTransitionScope,
                LocalSettings provides settings,
                LocalToaster provides toastState,
                LocalTTSState provides tts,
                LocalASRState provides asr,
            ) {
                Toaster(
                    state = toastState,
                    darkTheme = LocalDarkMode.current,
                    richColors = true,
                    alignment = Alignment.TopCenter,
                    showCloseButton = true,
                )
                TTSController()
                InterfaceModeChoiceHost(
                    settings = settings,
                    store = settingsStore,
                    eligible = migrationState !is MigrationState.Migrating &&
                        !settings.isNotConfigured() && atHome && normalLauncherEntry,
                    onChosen = { Navigator(backStack).navigateHome(it) },
                )
                // Easy chat has no workspaces, only the partner's computer; the introduction waits for the professional interface.
                WorkspaceDiscoveryHost(
                    seen = settings.remoteWorkspaceIntroSeen,
                    eligible = !settings.isImMode && migrationState !is MigrationState.Migrating && !modeChoiceLaunch &&
                        !settings.isNotConfigured() && atHome && normalLauncherEntry,
                    markSeen = { settingsStore.update { it.copy(remoteWorkspaceIntroSeen = true) } },
                    onOpenWorkspaces = { Navigator(backStack).navigate(Screen.Workspaces) },
                )
                WhaleThemeDiscoveryHost(
                    settings = settings,
                    store = settingsStore,
                    onExperienced = { Navigator(backStack).openFreshChat(settings) },
                    eligible = !workspaceIntroductionLaunch && migrationState !is MigrationState.Migrating &&
                        !modeChoiceLaunch && !settings.isNotConfigured() && atHome && normalLauncherEntry,
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true }
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        modifier = Modifier.fillMaxSize(),
                        // 同一帧内连续两次返回时 NavDisplay 的返回状态还没更新，会多回调一次，不加判断会把栈弹空
                        onBack = { if (backStack.size > 1) backStack.removeLastOrNull() },
                        transitionSpec = {
                            if (backStack.size == 1) fadeIn() togetherWith fadeOut()
                            else {
                                slideInHorizontally { it } togetherWith
                                    slideOutHorizontally { -it / 2 } + scaleOut(targetScale = 0.7f) + fadeOut()
                            }
                        },
                        popTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        predictivePopTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        entryProvider = entryProvider {
                            entry<Screen.Chat>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                    + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) { key ->
                                // Notifications, favorites and shares address conversations; the IM
                                // shell shows them inside the owning partner's thread instead.
                                if (settings.isImMode) {
                                    ImChatRedirect(key)
                                    return@entry
                                }
                                ProfessionalChatRoute(key) {
                                    ChatPage(
                                        id = Uuid.parse(key.id),
                                        text = key.text,
                                        files = key.files.map { it.toUri() },
                                        nodeId = key.nodeId?.let { Uuid.parse(it) },
                                        messageId = key.messageId?.let { Uuid.parse(it) },
                                    )
                                }
                            }

                            entry<Screen.Home>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                    + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) {
                                ImHomePage()
                            }

                            entry<Screen.ImMemory> { key -> ImMemoryPage(key.ownerId, key.assistantId) }
                            entry<Screen.ImAppearance> { ImAppearancePage() }
                            entry<Screen.ImNotifications> { ImNotificationsPage() }
                            entry<Screen.ImReadAloud> { ImReadAloudPage() }
                            entry<Screen.Update> { UpdatePage() }
                            entry<Screen.UpdateSettings> { UpdateSettingsPage() }
                            entry<Screen.ImBackup> { ImBackupPage() }
                            entry<Screen.ImDraw> { key -> ImDrawPage(key.gallery) }
                            entry<Screen.ImFavorites> { ImFavoritesPage() }
                            entry<Screen.ImTranslate> { ImTranslatePage() }
                            entry<Screen.AddPartner> { key -> ImAddPartnerPage(key.custom) }
                            entry<Screen.PartnerEdit> { key -> ImPartnerEditPage(key.assistantId, openLook = key.look) }
                            entry<Screen.PartnerComputer> { key -> PartnerComputerPage(Uuid.parse(key.assistantId)) }
                            entry<Screen.RevisionHistory> { key -> ImRevisionHistoryPage(key.subject, key.subjectId) }
                            entry<Screen.PartnerProfile> { key -> ImPartnerProfilePage(key.assistantId) }

                            entry<Screen.PartnerScreen> { key -> PartnerScreenPage(Uuid.parse(key.assistantId)) }
                            entry<Screen.PartnerSpaceFiles> { key -> PartnerSpaceFilesPage(Uuid.parse(key.assistantId)) }
                            entry<Screen.ComputerSetup> { key ->
                                ComputerSetupPage(ComputerSetupArgs(key.assistantId?.let(Uuid::parse), key.hostId, key.edit, key.screen, key.status, key.space, key.away))
                            }
                            entry<Screen.Computers> { ComputersPage() }
                            entry<Screen.RelayDiagnostics> { key -> me.ayuilos.miffan.ui.im.computer.RelayDiagnosticsPage(key.hostId) }
                            entry<Screen.ComputerDetail> { key -> ComputerDetailPage(key.hostId) }
                            entry<Screen.RemoteTaskDetail> { key ->
                                me.ayuilos.miffan.ui.im.computer.RemoteTaskDetailPage(key.hostId, key.taskId)
                            }
                            entry<Screen.AgentTools> { me.ayuilos.miffan.ui.im.computer.AgentToolsPage() }
                            entry<Screen.AgentToolEdit> { key ->
                                me.ayuilos.miffan.ui.im.computer.AgentToolEditPage(key.toolId, key.copyFrom)
                            }
                            entry<Screen.ComputerScreen> { key -> ComputerScreenPage(key.hostId) }
                            entry<Screen.ApprovalHistory> { key -> ImApprovalHistoryPage(Uuid.parse(key.assistantId)) }
                            entry<Screen.ImChatBackground> { key -> ImChatBackgroundPage(key.assistantId) }
                            entry<Screen.ImAiService> { ImAiServicePage() }
                            entry<Screen.Thread> { key ->
                                AgentThreadPage(
                                    assistantId = Uuid.parse(key.assistantId),
                                    focusMessageId = key.focusMessageId,
                                    initialText = key.text,
                                    initialFiles = key.files,
                                )
                            }

                            entry<Screen.PartnerChat> { key ->
                                me.ayuilos.miffan.ui.im.PartnerChatPage(chatId = Uuid.parse(key.chatId))
                            }

                            entry<Screen.GroupCreate> {
                                me.ayuilos.miffan.ui.im.GroupCreatePage()
                            }

                            entry<Screen.GroupInfo> { key ->
                                me.ayuilos.miffan.ui.im.GroupInfoPage(chatId = Uuid.parse(key.chatId))
                            }

                            entry<Screen.Onboarding>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                    + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) {
                                ImWelcomePage()
                            }

                            entry<Screen.ShareHandler> { key ->
                                ShareHandlerPage(
                                    text = key.text,
                                    image = key.streamUri
                                )
                            }

                            entry<Screen.History> {
                                HistoryPage()
                            }

                            entry<Screen.Favorite> {
                                FavoritePage()
                            }

                            entry<Screen.Assistant> {
                                AssistantPage()
                            }

                            entry<Screen.AssistantDetail> { key ->
                                AssistantDetailPage(key.id)
                            }

                            entry<Screen.AssistantBasic> { key ->
                                AssistantBasicPage(key.id)
                            }

                            entry<Screen.AssistantPrompt> { key ->
                                AssistantPromptPage(key.id)
                            }

                            entry<Screen.AssistantMemory> { key ->
                                AssistantMemoryPage(key.id)
                            }

                            entry<Screen.AssistantRequest> { key ->
                                AssistantRequestPage(key.id)
                            }

                            entry<Screen.AssistantMcp> { key ->
                                AssistantMcpPage(key.id)
                            }

                            entry<Screen.AssistantLocalTool> { key ->
                                AssistantLocalToolPage(key.id)
                            }

                            entry<Screen.AssistantInjections> { key ->
                                AssistantExtensionsPage(key.id)
                            }

                            entry<Screen.Translator> {
                                TranslatorPage()
                            }

                            entry<Screen.Setting> {
                                SettingPage()
                            }

                            entry<Screen.Backup> { key ->
                                BackupPage(tab = key.tab)
                            }

                            entry<Screen.ImageGen> {
                                ImageGenPage()
                            }

                            entry<Screen.WebView> { key ->
                                WebViewPage(key.url, key.contentId)
                            }

                            entry<Screen.SettingTheme> {
                                SettingThemePage()
                            }

                            entry<Screen.SettingPreferences> {
                                SettingPreferencesPage()
                            }

                            entry<Screen.SettingPreferencesTheme> {
                                SettingPreferencesThemePage()
                            }

                            entry<Screen.SettingPreferencesNotification> {
                                SettingPreferencesNotificationPage()
                            }

                            entry<Screen.SettingPreferencesGeneral> {
                                SettingPreferencesGeneralPage()
                            }

                            entry<Screen.SettingPreferencesUI> {
                                SettingPreferencesUIPage()
                            }

                            entry<Screen.SettingPreferencesNetwork> {
                                SettingPreferencesNetworkPage()
                            }

                            entry<Screen.SettingProvider> {
                                SettingProviderPage()
                            }

                            entry<Screen.SettingProviderDetail> { key ->
                                val id = Uuid.parse(key.providerId)
                                SettingProviderDetailPage(id = id)
                            }

                            entry<Screen.SettingModels> {
                                SettingModelPage()
                            }

                            entry<Screen.SettingAbout> {
                                SettingAboutPage()
                            }

                            entry<Screen.SettingSearch> {
                                SettingSearchPage()
                            }

                            entry<Screen.SettingSearchDetail> { key ->
                                val id = Uuid.parse(key.serviceId)
                                SettingSearchDetailPage(id)
                            }

                            entry<Screen.SettingSpeech> { key ->
                                SettingSpeechPage(openRecognition = key.recognition)
                            }

                            entry<Screen.SettingMcp> {
                                SettingMcpPage()
                            }

                            entry<Screen.SettingFiles> {
                                SettingFilesPage()
                            }

                            entry<Screen.SettingWeb> {
                                SettingWebPage()
                            }

                            entry<Screen.Debug> {
                                DebugPage()
                            }

                            entry<Screen.Log> {
                                LogPage()
                            }

                            entry<Screen.Extensions> {
                                ExtensionsPage()
                            }

                            entry<Screen.QuickMessages> {
                                QuickMessagesPage()
                            }

                            entry<Screen.Prompts> {
                                PromptPage()
                            }

                            entry<Screen.Workspaces> {
                                WorkspacePage()
                            }

                            entry<Screen.WorkspaceDetail> { key ->
                                WorkspaceDetailPage(
                                    id = key.id,
                                    initialArea = key.area,
                                    initialPath = key.path,
                                    openFiles = key.openFiles,
                                    scopeId = key.scopeId,
                                    scopeName = key.scopeName,
                                    initialHighlightFile = key.highlightFile,
                                )
                            }

                            entry<Screen.WorkspaceScreen> { key ->
                                val vm = koinViewModel<RemoteScreenVM>(
                                    parameters = { parametersOf(RemoteScreenArgs(key.id)) },
                                )
                                RemoteScreenPage(id = key.id, vm = vm)
                            }

                            entry<Screen.WorkspaceTerminal> { key ->
                                WorkspaceTerminalPage(
                                    id = key.id,
                                    scopeId = key.scopeId,
                                    scopeName = key.scopeName,
                                )
                            }

                            entry<Screen.WorkspaceFileEditor> { key ->
                                WorkspaceFileEditorPage(
                                    id = key.id,
                                    area = WorkspaceStorageArea.valueOf(key.area),
                                    path = key.path,
                                    scopeId = key.scopeId,
                                )
                            }

                            entry<Screen.WorkspaceFilePreview> { key ->
                                WorkspaceFilePreviewPage(
                                    id = key.id,
                                    path = key.path,
                                    scopeId = key.scopeId,
                                )
                            }

                            entry<Screen.MessageSearch> {
                                SearchPage()
                            }

                            entry<Screen.Stats> {
                                StatsPage()
                            }
                        }
                    )
                    if (BuildConfig.DEBUG) {
                        Text(
                            text = "[开发模式]",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                        )
                    }
                    AnimatedVisibility(
                        visible = migrationState is MigrationState.Migrating,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val state = migrationState as? MigrationState.Migrating
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.db_migrating),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                if (state != null) {
                                    Text(
                                        text = "v${state.from} → v${state.to}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

sealed interface Screen : NavKey {
    @Serializable
    data object Onboarding : Screen

    /** Root of the IM shell with the four bottom tabs. */
    @Serializable
    data object Home : Screen

    @Serializable
    data class PartnerProfile(val assistantId: String) : Screen

    @Serializable
    data class RevisionHistory(val subject: String, val subjectId: String) : Screen

    /** Memories under [ownerId]; [assistantId] adds that partner's "remember" switch on top. */
    @Serializable
    data class ImMemory(val ownerId: String, val assistantId: String? = null) : Screen

    /** Easy chat's appearance, notification and backup pages. */
    @Serializable
    data object ImAppearance : Screen

    @Serializable
    data object ImNotifications : Screen

    @Serializable
    data object ImReadAloud : Screen

    @Serializable
    data object ImBackup : Screen

    /** Easy chat's drawing page; [gallery] opens it on the album. */
    @Serializable
    data class ImDraw(val gallery: Boolean = false) : Screen

    @Serializable
    data object ImFavorites : Screen

    @Serializable
    data object ImTranslate : Screen

    /** Add a partner: from a template, or made from scratch, where [custom] starts. */
    @Serializable
    data class AddPartner(val custom: Boolean = false) : Screen

    /** A partner's name, personality and avatar. */
    @Serializable
    data class PartnerEdit(val assistantId: String, val look: Boolean = false) : Screen

    /** How a partner uses its computer: the computer, permission, tasks. */
    @Serializable
    data class PartnerComputer(val assistantId: String) : Screen

    /** One assistant's continuous IM timeline; [focusMessageId] scrolls to and highlights a message. */
    @Serializable
    data class Thread(
        val assistantId: String,
        val focusMessageId: String? = null,
        val text: String? = null,
        /** Content uris to attach to the draft, e.g. a photo from the camera shortcut. */
        val files: List<String> = emptyList(),
    ) : Screen

    /** A chat between partners, which the owner can read and join. */
    @Serializable
    data class PartnerChat(val chatId: String) : Screen

    /** Picks the partners of a new group chat. */
    @Serializable
    data object GroupCreate : Screen

    @Serializable
    data class GroupInfo(val chatId: String) : Screen

    @Serializable
    data class PartnerScreen(val assistantId: String) : Screen

    /** The Shared folder on a partner's own computer, to take files from and give files to. */
    @Serializable
    data class PartnerSpaceFiles(val assistantId: String) : Screen

    /** Connect a computer: for one partner, or with no partner from "my computers"; see ComputerSetupArgs. */
    @Serializable
    data class ComputerSetup(
        val assistantId: String? = null, val hostId: String? = null, val edit: Boolean = false, val screen: Boolean = false,
        /** A saved computer's status page instead of its setup; see ComputerSetupArgs.status. */
        val status: Boolean = false,
        /** Give the partner a mini box on the saved computer; see ComputerSetupArgs.space. */
        val space: Boolean = false,
        /** Set up the relay for the saved computer; see ComputerSetupArgs.away. */
        val away: Boolean = false,
    ) : Screen

    /** Easy chat's list of computers. */
    @Serializable
    data object Computers : Screen

    /** Tests a computer's relay from this phone's current network. */
    @Serializable
    data class RelayDiagnostics(val hostId: String) : Screen

    @Serializable
    data class ComputerDetail(val hostId: String) : Screen

    /** One scheduled task on a computer. */
    @Serializable
    data class RemoteTaskDetail(val hostId: String, val taskId: String) : Screen

    /** The agent tools scheduled tasks can run. */
    @Serializable
    data object AgentTools : Screen

    /** [toolId] opens a tool (presets read-only); [copyFrom] starts a new one from another; neither adds one. */
    @Serializable
    data class AgentToolEdit(val toolId: String? = null, val copyFrom: String? = null) : Screen

    /** A computer's screen without a partner conversation. */
    @Serializable
    data class ComputerScreen(val hostId: String) : Screen

    @Serializable
    data class ApprovalHistory(val assistantId: String) : Screen

    @Serializable
    data class ImChatBackground(val assistantId: String) : Screen

    @Serializable
    data object ImAiService : Screen

    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null,
        val messageId: String? = null,
    ) : Screen

    @Serializable
    data class ShareHandler(val text: String, val streamUri: String? = null) : Screen

    @Serializable
    data object History : Screen

    @Serializable
    data object Favorite : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    @Serializable
    data object Translator : Screen

    @Serializable
    data object Setting : Screen

    /** The professional backup page; [tab] opens local, WebDAV, S3 or the reminder. */

    @Serializable

    data class Backup(val tab: Int = 0) : Screen

    @Serializable
    data object ImageGen : Screen

    @Serializable
    data class WebView(val url: String = "", val contentId: String = "") : Screen

    @Serializable
    data object SettingTheme : Screen

    @Serializable
    data object SettingPreferences : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingPreferencesNetwork : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String) : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object Update : Screen

    @Serializable
    data object UpdateSettings : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data class SettingSpeech(val recognition: Boolean = false) : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object SettingWeb : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object Extensions : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data object Prompts : Screen

    @Serializable
    data object Workspaces : Screen

    @Serializable
    data class WorkspaceDetail(
        val id: String,
        val area: String? = null,
        val path: String? = null,
        val openFiles: Boolean = false,
        val scopeId: String? = null,
        val scopeName: String? = null,
        val highlightFile: String? = null,
    ) : Screen

    @Serializable
    data class WorkspaceScreen(val id: String) : Screen

    @Serializable
    data class WorkspaceTerminal(
        val id: String,
        val scopeId: String? = null,
        val scopeName: String? = null,
    ) : Screen

    @Serializable
    data class WorkspaceFileEditor(
        val id: String,
        val area: String,
        val path: String,
        val scopeId: String? = null,
    ) : Screen

    @Serializable
    data class WorkspaceFilePreview(
        val id: String,
        val path: String,
        val scopeId: String? = null,
    ) : Screen

    @Serializable
    data object MessageSearch : Screen

    @Serializable
    data object Stats : Screen
}

/** Shared by cold launches and notification taps while the activity is already running. */
internal fun workspaceNotificationDestination(intent: Intent?): Screen.WorkspaceDetail? =
    workspaceNotificationDestination(
        workspaceId = intent?.getStringExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_ID_EXTRA),
        area = intent?.getStringExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_AREA_EXTRA),
        path = intent?.getStringExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_PATH_EXTRA),
        scopeId = intent?.getStringExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_SCOPE_ID_EXTRA),
        highlightFile = intent?.getStringExtra(me.ayuilos.miffan.utils.OPEN_WORKSPACE_HIGHLIGHT_FILE_EXTRA),
    )

internal fun workspaceNotificationDestination(
    workspaceId: String?,
    area: String?,
    path: String?,
    scopeId: String? = null,
    highlightFile: String? = null,
): Screen.WorkspaceDetail? {
    val id = workspaceId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return Screen.WorkspaceDetail(
        id = id,
        area = area?.takeIf { it.isNotBlank() },
        path = path,
        openFiles = true,
        scopeId = scopeId?.takeIf { it.isNotBlank() },
        highlightFile = highlightFile?.takeIf { it.isNotBlank() },
    )
}

internal fun notificationDestination(
    chatId: String?,
    conversationId: String?,
    computerId: String? = null,
    update: Boolean = false,
): Screen? = when {
    chatId != null -> Screen.PartnerChat(chatId)
    conversationId != null -> Screen.Chat(conversationId)
    computerId != null -> Screen.ComputerSetup(hostId = computerId, status = true)
    update -> Screen.Update
    else -> null
}
