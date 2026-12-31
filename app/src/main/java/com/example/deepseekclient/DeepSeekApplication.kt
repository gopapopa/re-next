package com.example.deepseekclient

import android.app.Application
import com.example.deepseekclient.data.AgentToolExecutor
import com.example.deepseekclient.data.AccountRotator
import com.example.deepseekclient.data.AlpineShellRuntime
import com.example.deepseekclient.data.AuthHumanVerificationProvider
import com.example.deepseekclient.data.ChatProtocolAdapter
import com.example.deepseekclient.data.ChatRepository
import com.example.deepseekclient.data.ChatSearchIndexStore
import com.example.deepseekclient.data.LocalChatCacheStore
import com.example.deepseekclient.data.ClientHeaderContext
import com.example.deepseekclient.data.DeepSeekAuthRepository
import com.example.deepseekclient.data.DeepSeekAuthRequests
import com.example.deepseekclient.data.DeepSeekCallRepository
import com.example.deepseekclient.data.DeepSeekChatProofProvider
import com.example.deepseekclient.data.DeepSeekGuestPowProvider
import com.example.deepseekclient.data.DeepSeekHifClient
import com.example.deepseekclient.data.DeepSeekTransport
import com.example.deepseekclient.data.DeepSeekVoiceRepository
import com.example.deepseekclient.data.EncryptedAuthSessionStore
import com.example.deepseekclient.data.EncryptedCookieJar
import com.example.deepseekclient.data.FileUploadRepository
import com.example.deepseekclient.data.LocalAppDeviceIdProvider
import com.example.deepseekclient.data.MemoryWorkspaceStore
import com.example.deepseekclient.data.MfaTrustedDeviceManager
import com.example.deepseekclient.data.ShumeiPreferencesStore
import com.example.deepseekclient.data.SseStreamClient
import com.example.deepseekclient.data.SessionAccountMap
import com.example.deepseekclient.data.SubAgentRunner
import com.example.deepseekclient.data.ToolOutputStore
import com.example.deepseekclient.automation.AutomationScheduler
import com.example.deepseekclient.data.TokenStatsStore
import com.example.deepseekclient.data.automation.AutomationStore
import com.example.deepseekclient.data.connectors.ConnectorRepository
import com.example.deepseekclient.data.connectors.ConnectorRuntime
import com.example.deepseekclient.data.connectors.ConnectorSecretStore
import com.example.deepseekclient.data.skills.SkillRepository
import com.example.deepseekclient.ui.DeepSeekUiPrefs
import com.example.deepseekclient.ui.InteractiveHCaptchaCoordinator
import com.example.deepseekclient.ui.InteractiveShumeiCaptchaCoordinator

class AppContainer(val app: Application) {
    val uiPrefs = DeepSeekUiPrefs(app)
    val sessions = EncryptedAuthSessionStore(app)
    val cookieJar = EncryptedCookieJar(app)
    val deviceIdProvider = LocalAppDeviceIdProvider(app)
    val mfaDevices = MfaTrustedDeviceManager(app)
    val shumeiStore = ShumeiPreferencesStore(app)
    val hcaptchaCoordinator = InteractiveHCaptchaCoordinator()
    val shumeiCaptchaCoordinator = InteractiveShumeiCaptchaCoordinator()

    /** Round-robin cursor over all authenticated accounts (multi-account rotation). */
    val accountRotator = AccountRotator(sessions)
    /** Remembers which account owns each server chat session. */
    val sessionAccounts = SessionAccountMap(app)

    val transport = DeepSeekTransport(
        cookieJar = cookieJar,
        authTokenProvider = { accountId -> sessions.bearerTokenFor(accountId) },
        accountCookieJarProvider = { accountId ->
            EncryptedCookieJar(app, "${EncryptedCookieJar.DEFAULT_PREFS_NAME}_$accountId")
        }
    )
    val hifClient = DeepSeekHifClient(transport)
    private val headerContextProvider: () -> ClientHeaderContext = {
        ClientHeaderContext(deviceId = deviceIdProvider.deviceId(), hif = hifClient.currentMetadata())
    }
    val protocol = ChatProtocolAdapter(headerContextProvider = headerContextProvider)
    private val guestPow = DeepSeekGuestPowProvider(transport, headerContextProvider = headerContextProvider)
    private val chatPow = DeepSeekChatProofProvider(transport, headerContextProvider = headerContextProvider)

    private val humanVerification = object : AuthHumanVerificationProvider {
        override suspend fun shumeiVerification() =
            shumeiCaptchaCoordinator.awaitVerification(
                region = shumeiStore.savedRegion(),
                deviceId = shumeiStore.read().deviceId
            )

        override suspend fun hcaptchaToken() = hcaptchaCoordinator.awaitToken()
        override suspend fun deviceId(): String = shumeiStore.genuineDeviceId()
    }

    private val authRequests = DeepSeekAuthRequests(
        challenges = guestPow,
        humanVerification = humanVerification,
        headerContextProvider = headerContextProvider
    )

    val authRepo = DeepSeekAuthRepository(
        transport = transport,
        requests = authRequests,
        protocol = protocol,
        sessions = sessions,
        mfaDevices = mfaDevices
    )

    val chatRepo = ChatRepository(
        transport = transport,
        protocol = protocol,
        streamClient = SseStreamClient(transport),
        identity = shumeiStore,
        proof = chatPow
    )

    val voiceRepo = DeepSeekVoiceRepository(
        transport = transport,
        headerContextProvider = headerContextProvider
    )

    val callRepo = DeepSeekCallRepository(
        transport = transport,
        identity = shumeiStore,
        proof = chatPow,
        headerContextProvider = headerContextProvider
    )

    val fileUploadRepo = FileUploadRepository(
        context = app,
        transport = transport,
        proof = chatPow,
        headerContextProvider = headerContextProvider
    )

    val alpineRuntime = AlpineShellRuntime(app)
    val connectorRepo = ConnectorRepository(app)
    val connectorSecrets = ConnectorSecretStore(app)
    val connectorRuntime = ConnectorRuntime(app, connectorRepo, connectorSecrets)
    val skillRepo = SkillRepository(app)
    val memoryWorkspaceStore = MemoryWorkspaceStore(app)
    val chatSearchIndex = ChatSearchIndexStore(app)
    val localChatCache = LocalChatCacheStore(app)
    val tokenStatsStore = TokenStatsStore(app)
    val automationStore = AutomationStore(app)
    /** Oversized tool outputs are saved under filesDir/tool_out (= /app_files/tool_out in Alpine) for read_output/grep_output. */
    val toolOutputStore = ToolOutputStore(app.filesDir)

    val toolExecutor = AgentToolExecutor(
        runtime = alpineRuntime,
        connectors = connectorRuntime,
        memoryStore = memoryWorkspaceStore,
        fileUploadRepo = fileUploadRepo,
        skillRepo = skillRepo,
        connectorRepo = connectorRepo,
        automationStore = automationStore,
        onAutomationSync = { rule -> AutomationScheduler.syncRule(app, rule) },
        onAutomationCancel = { id -> AutomationScheduler.cancelRule(app, id) },
        connectedConnectorIdsProvider = {
            connectorRepo.cachedAll()
                .filter { !it.auth.requiresToken || it.auth.type.isBlank() || connectorSecrets.has(it.id) }
                .map { it.id }
                .toSet()
        },
        outputStore = toolOutputStore
    )

    /** Parallel child sessions (`subagent` tool); each session is created under its own stored account. */
    val subAgentRunner = SubAgentRunner(
        chatRepo = chatRepo,
        toolExecutor = toolExecutor,
        sessions = sessions,
        rotator = accountRotator,
        sessionAccounts = sessionAccounts
    )

    init {
        toolExecutor.subAgentRunner = subAgentRunner
    }
}

class DeepSeekApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        ru.noties.jlatexmath.JLatexMathAndroid.init(this)
        container = AppContainer(this)
    }
}
