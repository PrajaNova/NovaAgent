package dev.draco.launcher

import dev.draco.launcher.agent.tools.RealShizuku
import dev.draco.launcher.agent.tools.ShizukuAccess
import android.app.Application
import android.util.Log
import androidx.datastore.preferences.preferencesDataStore
import dev.draco.launcher.agent.AgentEngine
import dev.draco.launcher.agent.AgentService
import dev.draco.launcher.agent.TurnEngine
import dev.draco.launcher.agent.exec.ContactResolver
import dev.draco.launcher.agent.CommandRouter
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.ModelBackend
import dev.draco.launcher.agent.NanoModel
import dev.draco.launcher.agent.NanoStatus
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.cloud.ClaudeBackend
import dev.draco.launcher.agent.cloud.GeminiBackend
import dev.draco.launcher.agent.nano.NanoBackend
import dev.draco.launcher.agent.relay.RelayManager
import dev.draco.launcher.agent.relay.TermuxRelayStarter
import dev.draco.launcher.security.ApiKeyStore
import dev.draco.launcher.security.KeystoreApiKeyStore
import dev.draco.launcher.settings.CloudProvider
import javax.net.SocketFactory
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import java.time.LocalDateTime
import dev.draco.launcher.agent.exec.SystemActions
import dev.draco.launcher.agent.exec.ToolExecutor
import dev.draco.launcher.apps.AppIconLoader
import dev.draco.launcher.apps.AppLauncher
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.LauncherAppsSource
import androidx.room.Room
import androidx.work.WorkManager
import dev.draco.launcher.notes.NotesDb
import dev.draco.launcher.notes.NotesRepository
import dev.draco.launcher.notes.ReminderScheduler
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.voice.VoiceController
import dev.draco.launcher.voice.models.ModelManager
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.ui.home.PhoneBrainSettings
import android.net.ConnectivityManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import dev.draco.launcher.brain.PhoneBrain
import dev.draco.launcher.brain.llm.LiteRtEngineFactory
import dev.draco.launcher.brain.llm.LiteRtLlm
import dev.draco.launcher.brain.llm.ModelSlot
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private val Application.settingsDataStore by preferencesDataStore(name = "launcher_settings")
private val Application.launchStatsDataStore by preferencesDataStore(name = "launch_stats")

/** Manual wiring of every singleton. Call [init] once from [LauncherApp.onCreate]. */
object AppGraph {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var appRepository: AppRepository
        private set
    lateinit var appLauncher: AppLauncher
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var systemActions: SystemActions
        private set
    val shizuku: ShizukuAccess = RealShizuku()

    lateinit var launchStats: LaunchStats
        private set

    lateinit var appIconLoader: AppIconLoader
        private set

    lateinit var contactResolver: ContactResolver
        private set

    lateinit var notesRepository: NotesRepository
        private set

    val toolRegistry = ToolRegistry()

    lateinit var toolExecutor: ToolExecutor
        private set

    /** Cheap to hold: the ML Kit client is only created on first status()/complete(). */
    val nanoModel: NanoModel by lazy { NanoBackend(toolRegistry) }

    val commandRouter: CommandRouter by lazy {
        CommandRouter(
            parser = LocalParser({ appRepository.apps.value }, toolRegistry),
            registry = toolRegistry,
            nano = nanoModel,
            cloud = { cloudBackend() },
            clock = { LocalDateTime.now() },
        )
    }

    /** The default brain: local parser → Qwen on the phone; Nano/cloud only when Qwen isn't downloaded. */
    val phoneBrain: PhoneBrain by lazy {
        PhoneBrain(
            parser = LocalParser({ appRepository.apps.value }, toolRegistry),
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            fallback = commandRouter,
            fallbackAvailable = { nanoModel.status() == NanoStatus.AVAILABLE },
            registry = toolRegistry,
            trace = { if (BuildConfig.DEBUG) Log.d("DracoBrain", it) },
        )
    }

    /** Runs every chat turn (local parser, then the phone brain or agy over the relay). */
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            localParser = LocalParser({ appRepository.apps.value }, toolRegistry),
            phoneBrain = phoneBrain,
            relay = relayManager,
            relayToken = { withContext(Dispatchers.IO) { apiKeyStore.relayToken() } },
            allowList = { settingsRepository.settings.first().alwaysAllow },
            rememberAllow = { key -> settingsRepository.addAlwaysAllow(key) },
            clock = { LocalDateTime.now() },
            scope = agentScope,
            onTurnStarted = { AgentService.start(appContext) },
            toolRegistry = toolRegistry,
            debugLog = if (BuildConfig.DEBUG) { tag, msg -> Log.d(tag, msg) } else null,
        )
    }

    /** What the chat runs turns on: [agentEngine], or the scripted fake in `-PfakeAgent` debug builds. */
    val turnEngine: TurnEngine by lazy { DebugAgent.engine() ?: agentEngine }

    private val agentExceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e("AppGraph", "Uncaught agent coroutine error", t)
    }

    /** ACP reader/writer loops and cancel grace timers; off the main thread. */
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + agentExceptionHandler)

    lateinit var apiKeyStore: ApiKeyStore
        private set

    lateinit var relayManager: RelayManager
        private set

    /** Only built when Gemini is first used. */
    private val geminiHttp: OkHttpClient by lazy {
        OkHttpClient.Builder().callTimeout(CLOUD_TIMEOUT_S, TimeUnit.SECONDS).build()
    }

    private val cloudLock = Mutex()
    private var cachedCloud: Triple<CloudProvider, String, ModelBackend>? = null

    /**
     * The backend for the configured cloud/remote provider, or null unless enabled.
     * Gemini/Claude require an API key.
     */
    suspend fun cloudBackend(): ModelBackend? {
        val s = settingsRepository.settings.first()
        val provider = s.cloudProvider
        if (provider == CloudProvider.NONE || !s.useCloud) return null
        val config = withContext(Dispatchers.IO) { apiKeyStore.get(provider) }?.takeIf { it.isNotBlank() } ?: return null
        return cloudLock.withLock {
            cachedCloud?.takeIf { it.first == provider && it.second == config }?.third
                ?: createCloud(provider, config).also { cachedCloud = Triple(provider, config, it) }
        }
    }

    private fun createCloud(provider: CloudProvider, config: String): ModelBackend = when (provider) {
        CloudProvider.GEMINI -> GeminiBackend(geminiHttp, config, toolRegistry)
        CloudProvider.CLAUDE -> ClaudeBackend({ ClaudeBackend.client(config, Duration.ofSeconds(CLOUD_TIMEOUT_S)) }, toolRegistry)
        CloudProvider.NONE -> error("no cloud provider")
    }

    private const val CLOUD_TIMEOUT_S = 15L

    private var schedulerFactory: Lazy<ReminderScheduler>? = null

    /** Created on first use so WorkManager is not touched during app startup. */
    val reminderScheduler: ReminderScheduler
        get() = schedulerFactory!!.value

    private val modelHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(MODEL_CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(MODEL_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .build()
    }

    private var modelManagerFactory: Lazy<ModelManager>? = null

    /** Created on first use off the main thread ([phoneBrainMissing] triggers this during home startup). */
    val modelManager: ModelManager
        get() = modelManagerFactory!!.value

    private var voiceControllerFactory: Lazy<VoiceController>? = null

    /** Created on first use so voice runtime loads lazily on first mic tap. */
    val voiceController: VoiceController
        get() = voiceControllerFactory!!.value

    fun voiceControllerIfCreated(): VoiceController? =
        voiceControllerFactory?.takeIf { it.isInitialized() }?.value
    /** All LiteRT-LM native calls run on this one thread, so an unload always finishes before a reload. */
    private val llmNative by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "phone-brain-llm") }.asCoroutineDispatcher()
    }

    // Guarded by [slotLock] so the slot's initial foreground flag and later hooks can't interleave.
    private val slotLock = Any()
    private var appForeground = false
    private var slot: ModelSlot? = null
    private var slotFactory: (() -> ModelSlot)? = null

    /**
     * The phone brain's model (Qwen3 1.7B on LiteRT-LM). Created on first use; the model itself loads
     * lazily on the first generation. Used by [phoneBrain].
     */
    val modelSlot: ModelSlot
        get() = synchronized(slotLock) {
            slot ?: slotFactory!!().also { slot = it }
        }

    /** Qwen's download state, after the on-disk check (so the UI doesn't flash "Not downloaded"). */
    private fun phoneBrainModelState(): Flow<ModelState> = flow {
        modelManager.ready(VoiceModelId.LLM_QWEN3_1_7B)
        emitAll(modelManager.state(VoiceModelId.LLM_QWEN3_1_7B))
    }

    /** Neither downloaded nor downloading: the agent bar shows "Download the phone brain". */
    val phoneBrainMissing: Flow<Boolean>
        get() = phoneBrainModelState()
            .map { it is ModelState.Missing || it is ModelState.Failed }
            .onStart { emit(false) }

    /** Settings → Phone brain. */
    val phoneBrainSettings: PhoneBrainSettings by lazy {
        val id = VoiceModelId.LLM_QWEN3_1_7B
        PhoneBrainSettings(
            modelState = phoneBrainModelState(),
            slotState = modelSlot.state,
            freeSpaceOk = { modelManager.freeSpaceOk(id) },
            download = { modelManager.download(id) },
            cancelDownload = { modelManager.cancel(id) },
            deleteModel = { modelManager.delete(id) },
            evict = { block -> modelSlot.evict(block) },
            // No network info → assume metered, so the user is asked rather than charged.
            metered = { appContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true },
            scope = agentScope,
        )
    }

    /** From [MainActivity.onStart]: keep the phone brain loaded while Draco is visible. */
    fun onAppForeground() = synchronized(slotLock) {
        appForeground = true
        slot?.onForeground()
    }

    /** From [MainActivity.onStop]: the phone brain unloads after 2 min in the background. */
    fun onAppBackground() = synchronized(slotLock) {
        appForeground = false
        slot?.onBackground()
    }

    private const val MODEL_CONNECT_TIMEOUT_S = 30L
    private const val MODEL_READ_TIMEOUT_S = 60L

    private lateinit var appContext: Application

    fun init(app: Application) {
        appContext = app
        if (::appRepository.isInitialized) appRepository.stop()
        if (::appIconLoader.isInitialized) appIconLoader.stopObserving()
        cachedCloud = null
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
        settingsRepository = SettingsRepository(app.settingsDataStore)
        launchStats = LaunchStats(app.launchStatsDataStore)
        appIconLoader = AppIconLoader(app).also { it.startObserving() }
        apiKeyStore = KeystoreApiKeyStore(app)
        relayManager = RelayManager(
            tokens = { apiKeyStore.relayToken() },
            starter = TermuxRelayStarter(app),
            sockets = SocketFactory.getDefault(),
            port = RelayManager.DEFAULT_PORT,
            io = Dispatchers.IO,
        )
        systemActions = SystemActions(app)
        contactResolver = ContactResolver(app)
        notesRepository = NotesRepository(
            Room.databaseBuilder(app, NotesDb::class.java, "notes.db").build().dao(),
            System::currentTimeMillis,
        )
        schedulerFactory = lazy { ReminderScheduler(WorkManager.getInstance(app)) }
        modelManagerFactory = lazy { ModelManager(app, modelHttp, Dispatchers.IO, requireHttps = true) }
        voiceControllerFactory?.takeIf { it.isInitialized() }?.value?.shutdown()
        voiceControllerFactory = lazy { VoiceController(app, modelManager, scope) }
        synchronized(slotLock) {
            slot = null
            slotFactory = {
                ModelSlot(
                    modelFile = { modelManager.readyFile(VoiceModelId.LLM_QWEN3_1_7B) },
                    llm = LiteRtLlm(LiteRtEngineFactory(File(app.cacheDir, "litertlm"), llmNative), llmNative),
                    scope = agentScope,
                    foreground = appForeground, // read under slotLock (the getter holds it)
                )
            }
        }
        toolExecutor = ToolExecutor(
            context = app,
            registry = toolRegistry,
            apps = appRepository,
            appActions = appLauncher,
            contacts = contactResolver,
            system = systemActions,
            shizuku = shizuku,
            notes = notesRepository,
            reminders = { reminderScheduler },
        )
    }
}
