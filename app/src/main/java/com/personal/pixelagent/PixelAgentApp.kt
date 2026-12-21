package com.personal.pixelagent

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.agent.TextChatOrchestrator
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.context.SeenMessageTracker
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.gatekeeper.NotificationTriageEngine
import com.personal.pixelagent.gatekeeper.ZenModeController
import com.personal.pixelagent.network.HomeTextSearch
import com.personal.pixelagent.network.JoanClient
import com.personal.pixelagent.network.PhoneTools
import com.personal.pixelagent.ui.RecommendationFeed
import kotlinx.coroutines.launch
import android.app.KeyguardManager
import com.personal.pixelagent.observability.TraceLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

class AppContainer(context: Context, scope: CoroutineScope) {
    private val appContext = context.applicationContext

    val database: AppDatabase = AppDatabase.getInstance(appContext)
    val settingsStore: SecureSettingsStore = SecureSettingsStore(appContext)
    val traceLogger: TraceLogger = TraceLogger(database.agentDao())

    private val keyguard = appContext.getSystemService(KeyguardManager::class.java)
    private val http = OkHttpClient()
    internal val homeTexts = HomeTextSearch(appContext, database.agentDao())
    val joan: JoanClient = JoanClient(settingsStore,
        { identity, listener -> identity.connect(http, listener) },
        scope, { !keyguard.isDeviceLocked }, homeTexts::search, ::phoneTools)

    private fun phoneTools() =
        PhoneTools(appContext, database.agentDao(), toolExecutor, actionIntentCache, triageEngine::clearDigestVersions)

    val memoryRepository: MemoryRepository = MemoryRepository(
        dao = database.agentDao(),
        embeddingClient = null,
        traceLogger = traceLogger
    )

    val contextEngine: CommunicationContextEngine = CommunicationContextEngine(
        context = appContext,
        dao = database.agentDao()
    )

    val actionIntentCache: ActionIntentCache = ActionIntentCache(database.agentDao())

    val channelsManager: NotificationChannelsManager = NotificationChannelsManager(appContext).also {
        it.ensureChannelsCreated()
    }

    val zenModeController: ZenModeController = ZenModeController(appContext, settingsStore)

    val seenMessageTracker: SeenMessageTracker = SeenMessageTracker(
        context = appContext,
        dao = database.agentDao(),
        settingsStore = settingsStore,
        actionIntentCache = actionIntentCache,
        channelsManager = channelsManager,
        traceLogger = traceLogger
    )

    val triageEngine: NotificationTriageEngine = NotificationTriageEngine(
        context = appContext,
        dao = database.agentDao(),
        settingsStore = settingsStore,
        contextEngine = contextEngine,
        seenMessageTracker = seenMessageTracker,
        joan = joan,
        actionIntentCache = actionIntentCache,
        channelsManager = channelsManager,
        traceLogger = traceLogger
    )

    val toolExecutor: AgentToolExecutor = AgentToolExecutor(
        appContext = appContext,
        dao = database.agentDao(),
        settingsStore = settingsStore,
        memoryRepository = memoryRepository,
        actionIntentCache = actionIntentCache,
        channelsManager = channelsManager,
        traceLogger = traceLogger
    )

    val chatOrchestrator = TextChatOrchestrator(database.agentDao(), settingsStore, joan, toolExecutor)
    internal val picks = RecommendationFeed(settingsStore, joan)

    init {
        scope.launch(Dispatchers.Main.immediate) { picks.runSync(joan.status) }
        toolExecutor.onPrivateModeChanged = { enabled, _ ->
            chatOrchestrator.resetPrivate()
            if (!enabled && settingsStore.isPaired) scope.launch {
                joan.endPrivateSession()
            }
        }
        scope.launch {
            if (settingsStore.isPrivateModeActive()) toolExecutor.exitPrivateModeAndPurge()
            joan.ensureConnected()
        }
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = joan.networkAvailable(network.networkHandle)
            override fun onLost(network: Network) = joan.networkLost(network.networkHandle)
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                joan.networkBlocked(network.networkHandle, blocked)
        })
    }
}

class PixelAgentApp : Application() {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, applicationScope)
        container.seenMessageTracker.start()
    }
}
