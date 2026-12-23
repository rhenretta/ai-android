package com.personal.pixelagent

import android.app.Application
import com.google.firebase.FirebaseApp
import com.personal.pixelagent.network.wakeRegistration
import android.app.NotificationManager
import com.personal.pixelagent.network.PhoneUpdates
import com.personal.pixelagent.voice.JoanWakeService
import com.personal.pixelagent.voice.LiveVoiceForegroundService
import com.personal.pixelagent.widget.AgentVoiceWidgetProvider
import kotlinx.coroutines.withContext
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
import com.personal.pixelagent.network.WebsiteBridge
import com.personal.pixelagent.network.LinkedTextHistory
import com.personal.pixelagent.network.PhoneTools
import com.personal.pixelagent.network.PersonalTexts
import com.personal.pixelagent.network.androidPhoneName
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
    internal val homeTexts = HomeTextSearch(appContext, database.agentDao(),
        linkedHistory = LinkedTextHistory(settingsStore, database.agentDao()).also { it.start(scope) })
    val joan: JoanClient = JoanClient(settingsStore,
        { identity, listener -> identity.connect(http, listener) },
        scope, { !keyguard.isDeviceLocked }, homeTexts::search,
        { androidPhoneName(appContext) }, ::phoneTools).also {
            it.ruleDatabase = database
            if (FirebaseApp.getApps(appContext).isNotEmpty()) {
                it.wakeRegistration = { wakeRegistration(appContext) }
            }
        }

    internal val websites = WebsiteBridge(appContext, settingsStore, joan, joan.status,
        homeTexts, database.agentDao(), scope)
        .also { joan.websites = it }

    private val personalTexts = PersonalTexts(appContext, settingsStore, homeTexts, websites.inbox)
        .also { joan.personalText = it::handle }

    private fun phoneTools() =
        PhoneTools(database.agentDao(), toolExecutor, triageEngine::clearDigestVersions)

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
    internal val updates = PhoneUpdates(appContext, settingsStore, joan, scope)

    private suspend fun clearRemovedPhone() {
        // The encrypted grant was already removed. No stale origin can install
        // new work during this purge, and pairing is disabled until it finishes.
        withContext(Dispatchers.Main) {
            JoanWakeService.setEnabled(appContext, false)
            LiveVoiceForegroundService.stop(appContext)
            picks.reset()
            chatOrchestrator.clearPairingCache()
            seenMessageTracker.clearPairingCache()
            websites.inbox.clear()
        }
        updates.clearPairing()
        appContext.noBackupFilesDir.resolve("joan-invitation.json").delete()
        websites.store.load()
        triageEngine.clearPrivateCache {
            actionIntentCache.clear()
            database.clearAllTables()
            appContext.getSystemService(NotificationManager::class.java).cancelAll()
        }
        AgentVoiceWidgetProvider.requestRefresh(appContext)
    }

    init {
        joan.removal.purge = ::clearRemovedPhone
        updates.start()
        scope.launch(Dispatchers.Main.immediate) { picks.runSync(joan.status) }
        toolExecutor.onPrivateModeChanged = { enabled, _ ->
            joan.textSessions.clear()
            chatOrchestrator.resetPrivate()
            if (!enabled && settingsStore.isPaired) scope.launch {
                joan.endPrivateSession()
                joan.refreshWakeRegistration()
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
