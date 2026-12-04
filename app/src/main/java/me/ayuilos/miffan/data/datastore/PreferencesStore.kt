package me.ayuilos.miffan.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataMigration
import androidx.datastore.core.IOException
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.ayuilos.miffan.AppScope
import me.ayuilos.miffan.data.ai.mcp.McpServerConfig
import me.ayuilos.miffan.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.ayuilos.miffan.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.ayuilos.miffan.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.ayuilos.miffan.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.ayuilos.miffan.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.ayuilos.miffan.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.ayuilos.miffan.data.datastore.migration.PreferenceStoreV1Migration
import me.ayuilos.miffan.data.datastore.migration.PreferenceStoreV2Migration
import me.ayuilos.miffan.data.datastore.migration.PreferenceStoreV3Migration
import me.ayuilos.miffan.data.datastore.migration.dropRemovedSearchServices
import me.ayuilos.miffan.data.ai.tools.local.LocalToolOption
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.Avatar
import me.ayuilos.miffan.data.model.InjectionPosition
import me.ayuilos.miffan.data.model.InterfaceModeState
import me.ayuilos.miffan.data.model.initialInterfaceMode
import me.ayuilos.miffan.data.onboarding.initialOnboardingDone
import me.ayuilos.miffan.data.model.Lorebook
import me.ayuilos.miffan.data.model.PromptInjection
import me.ayuilos.miffan.data.model.QuickMessage
import me.ayuilos.miffan.data.model.ChatOrganization
import me.ayuilos.miffan.data.model.Tag
import me.ayuilos.miffan.data.model.WhaleThemeDiscovery
import me.ayuilos.miffan.data.revision.AssistantRevisionRecorder
import me.ayuilos.miffan.data.model.initialWhaleThemeDiscovery
import me.ayuilos.miffan.data.sync.s3.S3Config
import me.ayuilos.miffan.ui.theme.CustomTheme
import me.ayuilos.miffan.ui.theme.PresetThemes
import me.ayuilos.miffan.utils.JsonInstant
import me.ayuilos.miffan.utils.toMutableStateFlow
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import me.ayuilos.miffan.data.appsettings.transformAsrSecret
import me.ayuilos.miffan.data.appsettings.transformTtsSecret
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid

private const val TAG = "PreferencesStore"

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    produceMigrations = { context ->
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            WhaleThemeDiscoveryMigration(),
            InterfaceModeMigration(),
            OnboardingMigration(),
            AskUserDefaultMigration(),
        )
    }
)

/** The missing-key migration records discovery once, independently of app/data versions. */
internal class WhaleThemeDiscoveryMigration(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsStore.WHALE_THEME_DISCOVERY] == null

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        if (this[SettingsStore.WHALE_THEME_DISCOVERY] == null) {
            this[SettingsStore.WHALE_THEME_DISCOVERY] = JsonInstant.encodeToString(
                initialWhaleThemeDiscovery(
                    this[SettingsStore.LAUNCH_COUNT] ?: 0,
                    nowMillis(),
                    hasSavedProviders = this[SettingsStore.PROVIDERS] != null,
                )
            )
        }
    }

    override suspend fun cleanUp() = Unit
}

/** Records the initial shell once: IM for fresh installations, a pending choice for upgrades. */
internal class InterfaceModeMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsStore.INTERFACE_MODE] == null

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        if (this[SettingsStore.INTERFACE_MODE] == null) {
            this[SettingsStore.INTERFACE_MODE] = JsonInstant.encodeToString(
                initialInterfaceMode(
                    launchCount = this[SettingsStore.LAUNCH_COUNT] ?: 0,
                    hasSavedProviders = this[SettingsStore.PROVIDERS] != null,
                )
            )
        }
    }

    override suspend fun cleanUp() = Unit
}

/** Records once whether the first-run onboarding still has to run; installations already in use skip it. */
internal class OnboardingMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsStore.ONBOARDING_DONE] == null

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        if (this[SettingsStore.ONBOARDING_DONE] == null) {
            this[SettingsStore.ONBOARDING_DONE] = initialOnboardingDone(
                launchCount = this[SettingsStore.LAUNCH_COUNT] ?: 0,
                hasSavedProviders = this[SettingsStore.PROVIDERS] != null,
            )
        }
    }

    override suspend fun cleanUp() = Unit
}

/**
 * Asking the owner a question on a card became a default ability; partners made before that get it once.
 * Fresh installations have no stored partners yet and start from the new defaults.
 */
internal class AskUserDefaultMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsStore.ASK_USER_DEFAULTED] == null

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        this[SettingsStore.ASSISTANTS]?.let { stored -> this[SettingsStore.ASSISTANTS] = withAskUser(stored) }
        this[SettingsStore.ASK_USER_DEFAULTED] = true
    }

    override suspend fun cleanUp() = Unit
}

/** The stored partners with [LocalToolOption.AskUser] turned on; unreadable data is left as it is. */
internal fun withAskUser(assistantsJson: String): String = runCatching {
    val assistants = JsonInstant.decodeFromString<List<Assistant>>(assistantsJson)
    if (assistants.all { LocalToolOption.AskUser in it.localTools }) return assistantsJson
    JsonInstant.encodeToString(assistants.map {
        if (LocalToolOption.AskUser in it.localTools) it else it.copy(localTools = it.localTools + LocalToolOption.AskUser)
    })
}.getOrDefault(assistantsJson)

class SettingsStore(
    context: Context,
    scope: AppScope,
) : KoinComponent {
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val WHALE_THEME_DISCOVERY = stringPreferencesKey("whale_theme_discovery")
        val REMOTE_WORKSPACE_INTRO_SEEN = booleanPreferencesKey("remote_workspace_intro_seen")
        val INTERFACE_MODE = stringPreferencesKey("interface_mode")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val ASK_USER_DEFAULTED = booleanPreferencesKey("ask_user_defaulted")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val TITLE_MODEL = stringPreferencesKey("title_model")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val IMAGE_TOOL_MODEL = stringPreferencesKey("image_tool_model")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")
        val PARTNER_CONTACT_GRANTS = stringPreferencesKey("partner_contact_grants")
        val CHAT_ORGANIZATION = stringPreferencesKey("chat_organization")
        val MIFFAN_HELP_ENABLED = booleanPreferencesKey("miffan_help_enabled")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // Agent tools for scheduled tasks on computers (user-defined; presets are code)
        val AGENT_TOOLS = stringPreferencesKey("agent_tools")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")
    }

    private val dataStore = context.settingsStore
    private val updateMutex = Mutex()
    private val assistantRevisions by lazy { runCatching { get<AssistantRevisionRecorder>() }.getOrNull() }
    private val aiServicesRevisions by lazy {
        runCatching { get<me.ayuilos.miffan.data.revision.AiServicesRevisionRecorder>() }.getOrNull()
    }
    private val providerSecretCipher = ProviderSecretCipher()

    private val preferencesFlow = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }

    val settingsFlowRaw = preferencesFlow
        .distinctUntilChanged { old, new -> old.asMap() - LAUNCH_COUNT == new.asMap() - LAUNCH_COUNT }
        .map { preferences ->
            val (searchServicesJson, searchServiceSelected) = dropRemovedSearchServices(
                services = preferences[SEARCH_SERVICES]?.let { JsonInstant.parseToJsonElement(it).jsonArray }
                    ?: JsonArray(emptyList()),
                selected = preferences[SEARCH_SELECTED] ?: 0,
            )
            Settings(
                favoriteModels = preferences[FAVORITE_MODELS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelId = preferences[FAST_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                titleModelId = preferences[TITLE_MODEL]?.let { Uuid.parse(it) },
                translateModeId = preferences[TRANSLATE_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                enableSuggestion = preferences[ENABLE_SUGGESTION] != false,
                suggestionModelId = preferences[SUGGESTION_MODEL]?.let { Uuid.parse(it) },
                imageToolModelId = preferences[IMAGE_TOOL_MODEL]?.let { Uuid.parse(it) },
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = preferences[OCR_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                compressModelId = preferences[COMPRESS_MODEL]?.let { Uuid.parse(it) } ?: DEFAULT_AUTO_MODEL_ID,
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                assistantId = preferences[SELECT_ASSISTANT]?.let { Uuid.parse(it) }
                    ?: DEFAULT_ASSISTANT_ID,
                assistantTags = preferences[ASSISTANT_TAGS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                chatOrganization = decodeChatOrganization(preferences[CHAT_ORGANIZATION]),
                partnerContactGrants = preferences[PARTNER_CONTACT_GRANTS]?.let { JsonInstant.decodeFromString(it) } ?: emptyList(),
                miffanHelpEnabled = preferences[MIFFAN_HELP_ENABLED] != false,
                providers = JsonInstant
                    .decodeFromString<List<ProviderSetting>>(preferences[PROVIDERS] ?: "[]")
                    .transformProviderSecrets(providerSecretCipher::decrypt),
                assistants = JsonInstant.decodeFromString(preferences[ASSISTANTS] ?: "[]"),
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                themeId = preferences[THEME_ID] ?: PresetThemes[0].id,
                remoteWorkspaceIntroSeen = preferences[REMOTE_WORKSPACE_INTRO_SEEN] == true,
                interfaceMode = preferences[INTERFACE_MODE]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: InterfaceModeState(choicePending = true),
                onboardingDone = preferences[ONBOARDING_DONE] != false,
                whaleThemeDiscovery = preferences[WHALE_THEME_DISCOVERY]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: WhaleThemeDiscovery(settingsSeen = true),
                customThemes = preferences[CUSTOM_THEMES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                developerMode = preferences[DEVELOPER_MODE] == true,
                displaySetting = JsonInstant.decodeFromString(preferences[DISPLAY_SETTING] ?: "{}"),
                networkSetting = JsonInstant.decodeFromString(preferences[NETWORK_SETTING] ?: "{}"),
                searchServices = preferences[SEARCH_SERVICES]?.let {
                    JsonInstant.decodeFromJsonElement<List<SearchServiceOptions>>(searchServicesJson)
                        .transformSearchServiceSecrets(providerSecretCipher::decrypt)
                        .ifEmpty { listOf(SearchServiceOptions.DEFAULT) }
                } ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = preferences[SEARCH_COMMON]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: SearchCommonOptions(),
                searchServiceSelected = searchServiceSelected,
                mcpServers = preferences[MCP_SERVERS]?.let {
                    JsonInstant.decodeFromString<List<me.ayuilos.miffan.data.ai.mcp.McpServerConfig>>(it)
                        .transformMcpSecrets(providerSecretCipher::decrypt)
                } ?: emptyList(),
                agentTools = preferences[AGENT_TOOLS]?.let {
                    runCatching { JsonInstant.decodeFromString<List<me.ayuilos.miffan.data.remotetask.AgentToolDefinition>>(it) }.getOrNull()
                } ?: emptyList(),
                webDavConfig = preferences[WEBDAV_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: WebDavConfig(),
                s3Config = preferences[S3_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: S3Config(),
                ttsProviders = preferences[TTS_PROVIDERS]?.let {
                    JsonInstant.decodeFromString<List<TTSProviderSetting>>(it).map { provider ->
                        val current = if (provider is TTSProviderSetting.OpenRouter) provider.withCurrentModel() else provider
                        current.transformTtsSecret(providerSecretCipher::decrypt)
                    }
                } ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { Uuid.parse(it) }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                defaultTTSPlaybackSpeed = preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                asrProviders = preferences[ASR_PROVIDERS]?.let {
                    JsonInstant.decodeFromString<List<ASRProviderSetting>>(it).map { provider -> provider.transformAsrSecret(providerSecretCipher::decrypt) }
                } ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { Uuid.parse(it) },
                modeInjections = preferences[MODE_INJECTIONS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                lorebooks = preferences[LOREBOOKS]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                quickMessages = preferences[QUICK_MESSAGES]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: emptyList(),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: 8080,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = preferences[WEB_SERVER_LOCALHOST_ONLY] == true,
                backupReminderConfig = preferences[BACKUP_REMINDER_CONFIG]?.let {
                    JsonInstant.decodeFromString(it)
                } ?: BackupReminderConfig(),
            )
        }
        .map {
            var providers = it.providers
                .filterNot { provider ->
                    provider.id in REMOVED_SPONSOR_PROVIDER_IDS &&
                        (provider as? ProviderSetting.OpenAI)?.apiKey.isNullOrBlank()
                }
                .ifEmpty { DEFAULT_PROVIDERS }
                .toMutableList()
            DEFAULT_PROVIDERS.forEach { defaultProvider ->
                if (providers.none { it.id == defaultProvider.id }) {
                    providers.add(defaultProvider.copyProvider())
                }
            }
            providers = providers.map { provider ->
                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                if (defaultProvider != null) {
                    provider.copyProvider(
                        builtIn = defaultProvider.builtIn,
                        description = defaultProvider.description,
                        shortDescription = defaultProvider.shortDescription,
                    )
                } else provider
            }.toMutableList()
            val assistants = it.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
            DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
                if (assistants.none { it.id == defaultAssistant.id }) {
                    assistants.add(defaultAssistant.copy())
                }
            }
            val ttsProviders = it.ttsProviders
                .filterNot { provider ->
                    provider.id == REMOVED_AIHUBMIX_TTS_PROVIDER_ID &&
                        (provider as? TTSProviderSetting.OpenAI)?.apiKey.isNullOrBlank()
                }
                .ifEmpty { DEFAULT_TTS_PROVIDERS }
                .toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            it.copy(
                providers = providers,
                assistants = assistants,
                ttsProviders = ttsProviders,
            )
        }
        .map { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                }.distinct(),
                modeInjections = settings.modeInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
        .onEach {
            get<PebbleEngine>().templateCache.invalidateAll()
        }
        // 整份设置的 JSON 解码很重，收集方多在主线程，不能让它们各自在自己的线程上解码
        .flowOn(Dispatchers.Default)

    // 启动次数每次启动都会变，不放进 Settings，否则刚进入应用所有读取设置的界面就要重组一遍
    val launchCountFlow: Flow<Int> = preferencesFlow
        .map { preferences -> preferences[LAUNCH_COUNT] ?: 0 }
        .distinctUntilChanged()

    val settingsFlow = settingsFlowRaw
        .distinctUntilChanged()
        // 整份设置的比较也留在后台线程
        .flowOn(Dispatchers.Default)
        .toMutableStateFlow(scope, Settings.dummy())

    suspend fun update(settings: Settings) {
        updateMutex.withLock {
            updateUnlocked(settings)
        }
    }

    private suspend fun updateUnlocked(settings: Settings, launchCount: Int? = null): Boolean {
        if (settings.init) {
            Log.w(TAG, "Cannot update dummy settings")
            return false
        }
        val previousSettings = settingsFlow.value.takeUnless { it.init }
        val previousAssistants = previousSettings?.assistants
        dataStore.edit { preferences ->
            preferences[DYNAMIC_COLOR] = settings.dynamicColor
            preferences[THEME_ID] = settings.themeId
            preferences[REMOTE_WORKSPACE_INTRO_SEEN] = settings.remoteWorkspaceIntroSeen
            preferences[INTERFACE_MODE] = JsonInstant.encodeToString(settings.interfaceMode)
            preferences[ONBOARDING_DONE] = settings.onboardingDone
            preferences[WHALE_THEME_DISCOVERY] = JsonInstant.encodeToString(settings.whaleThemeDiscovery)
            preferences[CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
            preferences[DEVELOPER_MODE] = settings.developerMode
            preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(settings.displaySetting)
            preferences[NETWORK_SETTING] = JsonInstant.encodeToString(settings.networkSetting)

            preferences[FAVORITE_MODELS] = JsonInstant.encodeToString(settings.favoriteModels)
            preferences[SELECT_MODEL] = settings.chatModelId.toString()
            preferences[FAST_MODEL] = settings.fastModelId.toString()
            preferences[FAST_MODEL_REASONING_LEVEL] = settings.fastModelReasoningLevel.name
            settings.titleModelId?.let {
                preferences[TITLE_MODEL] = it.toString()
            } ?: preferences.remove(TITLE_MODEL)
            preferences[TRANSLATE_MODEL] = settings.translateModeId.toString()
            preferences[ENABLE_SUGGESTION] = settings.enableSuggestion
            settings.suggestionModelId?.let {
                preferences[SUGGESTION_MODEL] = it.toString()
            } ?: preferences.remove(SUGGESTION_MODEL)
            settings.imageToolModelId?.let {
                preferences[IMAGE_TOOL_MODEL] = it.toString()
            } ?: preferences.remove(IMAGE_TOOL_MODEL)
            preferences[IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
            preferences[TITLE_PROMPT] = settings.titlePrompt
            preferences[TRANSLATION_PROMPT] = settings.translatePrompt
            preferences[TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
            preferences[SUGGESTION_PROMPT] = settings.suggestionPrompt
            preferences[OCR_MODEL] = settings.ocrModelId.toString()
            preferences[OCR_PROMPT] = settings.ocrPrompt
            preferences[COMPRESS_MODEL] = settings.compressModelId.toString()
            preferences[COMPRESS_PROMPT] = settings.compressPrompt

            preferences[PROVIDERS] = JsonInstant.encodeToString(
                settings.providers.transformProviderSecrets(providerSecretCipher::encrypt)
            )

            preferences[ASSISTANTS] = JsonInstant.encodeToString(settings.assistants)
            preferences[SELECT_ASSISTANT] = settings.assistantId.toString()
            preferences[ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)
            preferences[CHAT_ORGANIZATION] = JsonInstant.encodeToString(settings.chatOrganization)
            preferences[PARTNER_CONTACT_GRANTS] = JsonInstant.encodeToString(settings.partnerContactGrants)
            preferences[MIFFAN_HELP_ENABLED] = settings.miffanHelpEnabled

            preferences[SEARCH_SERVICES] = JsonInstant.encodeToString(
                settings.searchServices.transformSearchServiceSecrets(providerSecretCipher::encrypt))
            preferences[SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
            preferences[SEARCH_SELECTED] = settings.searchServiceSelected.coerceIn(0, settings.searchServices.size - 1)

            preferences[MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers.transformMcpSecrets(providerSecretCipher::encrypt))
            preferences[AGENT_TOOLS] = JsonInstant.encodeToString(settings.agentTools)
            preferences[WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
            preferences[S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
            preferences[TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders.map { it.transformTtsSecret(providerSecretCipher::encrypt) })
            settings.selectedTTSProviderId?.let {
                preferences[SELECTED_TTS_PROVIDER] = it.toString()
            } ?: preferences.remove(SELECTED_TTS_PROVIDER)
            preferences[DEFAULT_TTS_PLAYBACK_SPEED] = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
            preferences[ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders.map { it.transformAsrSecret(providerSecretCipher::encrypt) })
            settings.selectedASRProviderId?.let {
                preferences[SELECTED_ASR_PROVIDER] = it.toString()
            } ?: preferences.remove(SELECTED_ASR_PROVIDER)
            preferences[MODE_INJECTIONS] = JsonInstant.encodeToString(settings.modeInjections)
            preferences[LOREBOOKS] = JsonInstant.encodeToString(settings.lorebooks)
            preferences[QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
            preferences[WEB_SERVER_ENABLED] = settings.webServerEnabled
            preferences[WEB_SERVER_PORT] = settings.webServerPort
            preferences[WEB_SERVER_JWT_ENABLED] = settings.webServerJwtEnabled
            preferences[WEB_SERVER_ACCESS_PASSWORD] = settings.webServerAccessPassword
            preferences[WEB_SERVER_LOCALHOST_ONLY] = settings.webServerLocalhostOnly
            preferences[BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
            if (launchCount != null) preferences[LAUNCH_COUNT] = launchCount
        }
        // Publish only after DataStore has committed successfully. This prevents observers from
        // seeing a configuration that is later rolled back because persistence failed.
        settingsFlow.value = settings
        if (previousAssistants != null) {
            assistantRevisions?.onAssistantsChanged(previousAssistants, settings.assistants)
        }
        if (previousSettings != null) aiServicesRevisions?.onSettingsChanged(previousSettings, settings)
        return true
    }

    suspend fun update(fn: (Settings) -> Settings) {
        updateMutex.withLock {
            updateUnlocked(fn(settingsFlow.value))
        }
    }

    suspend fun updateIfCurrent(expected: Settings, fn: (Settings) -> Settings): Boolean {
        return updateMutex.withLock {
            val current = settingsFlow.value
            if (current != expected) return@withLock false
            updateUnlocked(fn(current))
        }
    }

    suspend fun incrementLaunchCount(): Int {
        var count = 0
        dataStore.edit { preferences ->
            count = (preferences[LAUNCH_COUNT] ?: 0) + 1
            preferences[LAUNCH_COUNT] = count
        }
        return count
    }

    suspend fun restoreSettings(settings: Settings, launchCount: Int) {
        updateMutex.withLock { updateUnlocked(settings, launchCount) }
    }

    suspend fun setLaunchCount(count: Int) {
        dataStore.edit { preferences -> preferences[LAUNCH_COUNT] = count }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        update { settings ->
            settings.copy(assistantId = assistantId)
        }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(chatModelId = modelId)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val remoteWorkspaceIntroSeen: Boolean = false,
    // Settings without a recorded shell (such as older backups) keep the professional shell and ask.
    val interfaceMode: InterfaceModeState = InterfaceModeState(choicePending = true),
    // Settings without the flag (such as older backups) belong to someone past the first run.
    val onboardingDone: Boolean = true,
    val whaleThemeDiscovery: WhaleThemeDiscovery = WhaleThemeDiscovery(),
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val titleModelId: Uuid? = null,
    val imageToolModelId: Uuid? = null,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    val enableSuggestion: Boolean = true,
    val suggestionModelId: Uuid? = null,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val compressModelId: Uuid = Uuid.random(),
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    /** Easy-mode Chats list pins and groups. */
    val chatOrganization: ChatOrganization = ChatOrganization(),
    /** Partners the owner allowed to contact each other. */
    val partnerContactGrants: List<me.ayuilos.miffan.data.model.PartnerPair> = emptyList(),
    val miffanHelpEnabled: Boolean = true,
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    /** The user's own agent tools for scheduled tasks; built-in presets are not stored. */
    val agentTools: List<me.ayuilos.miffan.data.remotetask.AgentToolDefinition> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    val webServerJwtEnabled: Boolean = false,
    val webServerAccessPassword: String = "",
    val webServerLocalhostOnly: Boolean = false,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    // Empty means the official download source, including for existing installations/backups.
    val updateDownloadBaseUrl: String = "",
    val enableAutoRetry: Boolean = true,
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
enum class UpdateReminder {
    /** Only the red dot inside the app. */
    @SerialName("badge")
    BADGE,

    /** The red dot, plus one system notification per version while Miffan is in the background. */
    @SerialName("badge_and_notify")
    BADGE_AND_NOTIFY,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    val updateReminder: UpdateReminder = UpdateReminder.BADGE_AND_NOTIFY,
    // Off by default: downloading 30 MB without being asked surprises people.
    val updateAutoDownloadOnWifi: Boolean = false,
    val updateShowWhatsNew: Boolean = true,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = true,
    val enableLiveUpdateNotification: Boolean = true,
    val keepAwakeDuringTasks: Boolean = true,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "miffan_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
    /** Easy chat's reminder was put off until then (epoch millis). */
    val snoozedUntil: Long = 0L,
)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

/** The model that translates: the one picked for it, or the default chat model when none is. */
fun Settings.translationModel(): Model? = findModelById(translateModeId, fallback = chatModelId)

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return selectedTTSProviderId?.let { id ->
        ttsProviders.find { it.id == id }
    } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = ""
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
)

// 上游赞助商（AiHubMix、随想AI网关）曾作为内置提供商写入用户设置；未填写 API Key 的残留条目在读取时清理
private val REMOVED_SPONSOR_PROVIDER_IDS = setOf(
    Uuid.parse("1b1395ed-b702-4aeb-8bc1-b681c4456953"),
    Uuid.parse("aecf04fd-cb5c-4582-aed2-e8bf393923fd"),
)
private val REMOVED_AIHUBMIX_TTS_PROVIDER_ID = Uuid.parse("e36b22ef-ca82-40ab-9e70-60cad861911c")

internal val DEFAULT_ASSISTANTS_IDS = DEFAULT_ASSISTANTS.map { it.id }

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)
