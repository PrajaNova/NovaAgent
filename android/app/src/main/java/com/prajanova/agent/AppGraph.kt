package com.prajanova.agent

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.prajanova.agent.agent.bubble.BubbleController
import com.prajanova.agent.settings.LauncherSettings
import com.prajanova.agent.skills.SkillCatalog
import com.prajanova.agent.skills.fromAssets
import com.prajanova.agent.agent.tools.NoticeStore
import com.prajanova.agent.agent.tools.RealShizuku
import com.prajanova.agent.agent.tools.ShizukuAccess
import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.datastore.preferences.preferencesDataStore
import com.prajanova.agent.agent.AgentEngine
import com.prajanova.agent.agent.TurnEngine
import com.prajanova.agent.agent.exec.ContactResolver
import com.prajanova.agent.agent.LocalParser
import com.prajanova.agent.agent.ToolRegistry
import com.prajanova.agent.agent.TurnService
import com.prajanova.agent.security.KeystoreSecretStore
import com.prajanova.agent.security.SecretStore
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import java.time.LocalDateTime
import com.prajanova.agent.agent.exec.SystemActions
import com.prajanova.agent.agent.exec.ToolExecutor
import com.prajanova.agent.apps.AppIconLoader
import com.prajanova.agent.apps.AppLauncher
import com.prajanova.agent.apps.LaunchStats
import com.prajanova.agent.apps.AppRepository
import com.prajanova.agent.apps.LauncherAppsSource
import androidx.room.Room
import androidx.work.WorkManager
import com.prajanova.agent.chats.ChatDb
import com.prajanova.agent.chats.ChatStore
import com.prajanova.agent.memory.ChatMemory
import com.prajanova.agent.memory.MemoryDb
import com.prajanova.agent.notes.NotesDb
import com.prajanova.agent.notes.NotesRepository
import com.prajanova.agent.notes.ReminderScheduler
import com.prajanova.agent.schedule.ScheduledTaskDb
import com.prajanova.agent.schedule.TaskScheduler
import com.prajanova.agent.settings.SettingsRepository
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.models.ModelManager
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.ResumableFetch
import com.prajanova.agent.brain.models.LlmModels
import com.prajanova.agent.brain.models.ModelRegistry
import com.prajanova.agent.brain.models.folder
import com.prajanova.agent.ui.home.PhoneBrainSettings
import android.net.ConnectivityManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import com.prajanova.agent.attach.AttachmentStore
import com.prajanova.agent.attach.AttachmentTurn
import com.prajanova.agent.attach.DocSearch
import com.prajanova.agent.attach.LiteRtEmbedder
import com.prajanova.agent.brain.PhoneBrain
import com.prajanova.agent.brain.llm.SlotState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModels
import com.prajanova.agent.brain.ScreenTask
import com.prajanova.agent.brain.llm.LiteRtEngineFactory
import com.prajanova.agent.brain.llm.LiteRtLlm
import com.prajanova.agent.brain.llm.LlmOptions
import com.prajanova.agent.brain.llm.LlmRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import com.prajanova.agent.brain.llm.MemoryGate
import com.prajanova.agent.brain.llm.NpuSupport
import com.prajanova.agent.brain.llm.ModelSlot
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Application.settingsDataStore by preferencesDataStore(name = "launcher_settings")
private val Application.launchStatsDataStore by preferencesDataStore(name = "launch_stats")
private val Application.phoneBrainModelsDataStore by preferencesDataStore(name = "phone_brain_models")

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

    /** What NovaAgent remembers about the user, and the summary of a long chat. */
    lateinit var memory: ChatMemory
        private set

    /** Saved chat threads and messages. */
    lateinit var chats: ChatStore
        private set

    /** Recent notifications, in memory; fed by [com.prajanova.agent.agent.NovaNotificationListener]. */
    val notices: NoticeStore by lazy {
        NoticeStore(enabled = {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(appContext).contains(appContext.packageName)
        })
    }

    val toolRegistry = ToolRegistry()

    /** The skills shipped in assets; a malformed one is skipped and logged. */
    val skills: SkillCatalog by lazy {
        SkillCatalog.fromAssets(
            appContext.assets,
            com.prajanova.agent.agent.tools.ALL_TOOLS.map { it.spec.name }.toSet(),
        ) { Log.w("NovaSkills", it) }
    }

    lateinit var toolExecutor: ToolExecutor
        private set

    private val screenTask: ScreenTask by lazy {
        ScreenTask(
            generate = { modelSlot.generate(it) },
            screen = com.prajanova.agent.agent.NovaAccessibilityService.Bridge,
            apps = { appRepository.apps.value },
            launch = appLauncher::launch,
            options = ::brainOptions,
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
        )
    }

    /** The only brain: local parser → the active phone-brain model. */
    val phoneBrain: PhoneBrain by lazy {
        PhoneBrain(
            parser = LocalParser({ appRepository.apps.value }, toolRegistry),
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            registry = toolRegistry,
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            modelId = { modelRegistry.active.first().id },
            skills = skills,
            memory = memory,
            options = ::brainOptions,
            screenTask = screenTask,
        )
    }

    /**
     * The same model for scheduled tasks, with no tools or skills and no local parser, so it can only write text:
     * [com.prajanova.agent.schedule.runUnattended] reads what it needs.
     */
    val unattendedBrain: PhoneBrain by lazy {
        PhoneBrain(
            parser = LocalParser({ emptyList() }, ToolRegistry(emptyList())),
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            registry = ToolRegistry(emptyList()),
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            modelId = { modelRegistry.active.first().id },
            memory = memory,
            options = ::brainOptions,
            learns = false,
        )
    }

    /** Runs every chat turn (local parser, then the phone brain). */
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            localParser = LocalParser({ appRepository.apps.value }, toolRegistry),
            phoneBrain = phoneBrain,
            clock = { LocalDateTime.now() },
            scope = agentScope,
            onTurnStarted = { TurnService.start(appContext) },
            debugLog = if (BuildConfig.DEBUG) { tag, msg -> Log.d(tag, msg) } else null,
            attachmentTurns = { attachmentTurn.about(it) },
            onRememberReopened = { text, fromFile ->
                if (fromFile) phoneBrain.rememberAttachmentReply(text)
                else phoneBrain.rememberTaintedReply(text)
            },
        )
    }

    /** Pictures and documents the user attached to the chat. */
    lateinit var attachments: AttachmentStore
        private set

    private val docSearch: DocSearch by lazy {
        DocSearch(
            modelFile = { modelManager.ready(VoiceModelId.DOC_SEARCH)?.let { File(it, VoiceModels[VoiceModelId.DOC_SEARCH].fileName) } },
            native = Dispatchers.IO.limitedParallelism(1),
            open = { LiteRtEmbedder(it, File(appContext.cacheDir, "litertlm")) },
        )
    }

    private val attachmentTurn: AttachmentTurn by lazy {
        AttachmentTurn(
            generate = { modelSlot.generate(it) },
            options = ::brainOptions,
            reader = attachments,
            rank = docSearch::rank,
            available = { modelSlot.awaitSwitch(); modelSlot.available() },
            loading = { modelSlot.state.value !is SlotState.Ready },
            failure = phoneBrain::unavailable,
            reload = modelSlot::requestReload,
            onReply = phoneBrain::rememberAttachmentReply,
        )
    }

    /** What the chat runs turns on: [agentEngine], or the scripted fake in `-PfakeAgent` debug builds. */
    val turnEngine: TurnEngine by lazy { DebugAgent.engine() ?: agentEngine }

    private val agentExceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e("AppGraph", "Uncaught agent coroutine error", t)
    }

    /** Engine and phone-brain work; off the main thread. */
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + agentExceptionHandler)
    internal val bgScope: CoroutineScope get() = agentScope

    /** Encrypted secrets (Hugging Face tokens). Built in [init] so retired entries are cleared. */
    lateinit var secretStore: SecretStore
        private set

    lateinit var taskScheduler: TaskScheduler
        private set

    /** Sets every scheduled task's alarm again; at app start, after a reboot and when the clock changes. */
    fun armTasks() {
        agentScope.launch { taskScheduler.armAll() }
    }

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

    /** Voice models. Created on first use (first mic tap or Settings → Voice). */
    val modelManager: ModelManager
        get() = modelManagerFactory!!.value

    /** Phone-brain models: the built-ins plus the ones added by link. */
    lateinit var modelRegistry: ModelRegistry
        private set

    private var llmModelsFactory: Lazy<LlmModels>? = null

    /** Downloads and files of [modelRegistry]'s models. Created on first use. */
    val llmModels: LlmModels
        get() = llmModelsFactory!!.value

    private val latestSettings = MutableStateFlow(LauncherSettings())
    private var settingsJob: Job? = null

    private var voiceControllerFactory: Lazy<VoiceController>? = null

    /** Created on first use so voice runtime loads lazily on first mic tap. */
    val voiceController: VoiceController
        get() = voiceControllerFactory!!.value

    private var bubbleControllerFactory: Lazy<BubbleController>? = null

    /** Floating voice bubble controller; created lazily when the bubble is shown. */
    val bubbleController: BubbleController
        get() = bubbleControllerFactory!!.value

    fun bubbleControllerIfCreated(): BubbleController? =
        bubbleControllerFactory?.takeIf { it.isInitialized() }?.value

    fun isBubbleInUse(): Boolean = bubbleControllerIfCreated()?.inUse == true

    /**
     * Loads the reply model in the background while the user is still speaking; the first message after launch
     * otherwise waits several seconds for it. Best effort: a failure shows up on the message itself, as before.
     */
    private fun warmPhoneBrain() {
        agentScope.launch { runCatching { modelSlot.warmUp() } }
    }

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
     * The phone brain's active model on LiteRT-LM. Created on first use; the model itself loads
     * lazily on the first generation. Used by [phoneBrain].
     */
    val modelSlot: ModelSlot
        get() = synchronized(slotLock) {
            slot ?: slotFactory!!().also { slot = it }
        }

    /** Active model's download state, after the on-disk check (so the UI doesn't flash "Not downloaded"). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun activeModelState(): Flow<ModelState> =
        modelRegistry.active
            .map { it.id }
            .distinctUntilChanged()
            .flatMapLatest { id ->
                flow {
                    llmModels.readyFile(id)
                    emitAll(llmModels.state(id))
                }
            }

    /** Active model is neither downloaded nor downloading: the agent bar shows "Download the phone brain". */
    val phoneBrainMissing: Flow<Boolean>
        get() = activeModelState()
            .map { it is ModelState.Missing || it is ModelState.Failed }
            .onStart { emit(false) }

    /** Settings → Phone brain. */
    val phoneBrainSettings: PhoneBrainSettings by lazy {
        PhoneBrainSettings(
            registry = modelRegistry,
            modelState = llmModels::state,
            slotState = modelSlot.state,
            freeSpaceOk = llmModels::freeSpaceOk,
            download = llmModels::download,
            cancelDownload = llmModels::cancel,
            deleteModel = llmModels::delete,
            evict = { block -> modelSlot.evict(ModelSlot.EvictReason.DELETE) { block() } },
            useModel = ::useModel,
            probeSize = llmModels::probeSize,
            memoryNeed = memoryGate::need,
            likelyTooBig = memoryGate::likelyTooBig,
            // No network info → assume metered, so the user is asked rather than charged.
            metered = { appContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true },
            scope = agentScope,
        )
    }

    /** Refuses a model load when free memory is short and checks whether a download fits the phone's RAM. */
    val memoryGate: MemoryGate by lazy {
        MemoryGate(
            availBytes = { memoryInfo().availMem },
            totalBytes = { memoryInfo().totalMem },
        )
    }

    private fun memoryInfo(): ActivityManager.MemoryInfo = ActivityManager.MemoryInfo().also {
        appContext.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it)
    }

    /** Switches the active phone-brain model, unloading any currently loaded or generating model first. */
    suspend fun useModel(id: String) {
        modelSlot.evict(ModelSlot.EvictReason.SWITCH) { modelRegistry.setActive(id) }
    }

    /** The owner's model settings, within what the active model can take. */
    private suspend fun brainOptions(): LlmOptions =
        settingsRepository.settings.first().brain.fitting(modelRegistry.active.first().maxContextTokens)

    /** Saves the model settings; a new context length or processor unloads the model, so its next use loads with them. */
    suspend fun setBrainOptions(new: LlmOptions) {
        val old = settingsRepository.settings.first().brain
        if (new.contextTokens == old.contextTokens && new.cpu == old.cpu) return settingsRepository.setBrain(new)
        modelSlot.evict(ModelSlot.EvictReason.SWITCH) {
            modelRegistry.adjustPeaks { peak ->
                val moved = peak + (new.contextTokens - old.contextTokens) * LlmOptions.BYTES_PER_CONTEXT_TOKEN
                moved.takeIf { new.cpu == old.cpu && it > 0 }
            }
            settingsRepository.setBrain(new)
        }
    }

    private suspend fun recordPssPeak(file: File, vision: Boolean) {
        val pssBytes = Debug.getPss() * 1024L
        if (pssBytes <= 0L) return
        val folder = file.parentFile?.name
        val model = modelRegistry.models.first().firstOrNull { it.folder == folder } ?: return
        modelRegistry.recordPeak(model.id, pssBytes, vision)
    }

    internal fun logLoadMemory(modelId: String, vision: Boolean, ctx: Int) {
        if (!BuildConfig.DEBUG) return
        val pssBytes = Debug.getPss() * 1024L
        val gfxKb = Debug.MemoryInfo().also(Debug::getMemoryInfo).getMemoryStat("summary.graphics") ?: "?"
        Log.d("NovaBrain", "model=$modelId vision=$vision ctx=$ctx pss=$pssBytes gfx=$gfxKb")
    }

    /** From [MainActivity.onStart]: keep the phone brain loaded while NovaAgent is visible. */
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
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
        settingsRepository = SettingsRepository(app.settingsDataStore)
        settingsJob?.cancel()
        settingsJob = scope.launch { settingsRepository.settings.collect { latestSettings.value = it } }
        launchStats = LaunchStats(app.launchStatsDataStore)
        attachments = AttachmentStore(app, Dispatchers.IO, onDelete = { attachmentTurn.forget(); docSearch.forget() })
            .also { store ->
                val startedAt = System.currentTimeMillis()
                scope.launch(Dispatchers.IO) { store.clearOld(startedAt) }
            }
        appIconLoader = AppIconLoader(app).also { it.startObserving() }
        secretStore = KeystoreSecretStore(app).also { store -> scope.launch(Dispatchers.IO) { store.clearRetired() } }
        systemActions = SystemActions(app)
        contactResolver = ContactResolver(app)
        notesRepository = NotesRepository(
            Room.databaseBuilder(app, NotesDb::class.java, "notes.db").build().dao(),
            System::currentTimeMillis,
        )
        memory = ChatMemory(
            Room.databaseBuilder(app, MemoryDb::class.java, "memory.db").build().dao(),
            generate = { modelSlot.generate(it) },
            scope = agentScope,
            clock = System::currentTimeMillis,
            log = { if (BuildConfig.DEBUG) Log.d("NovaMemory", it) },
        )
        chats = ChatStore(
            Room.databaseBuilder(app, ChatDb::class.java, "chats.db").build().dao(),
            clock = System::currentTimeMillis,
            log = { if (BuildConfig.DEBUG) Log.d("NovaChats", it) },
        )
        taskScheduler = TaskScheduler(
            app,
            Room.databaseBuilder(app, ScheduledTaskDb::class.java, "tasks.db")
                .addMigrations(ScheduledTaskDb.MIGRATION_1_2)
                .build().dao(),
            clock = { LocalDateTime.now() },
        )
        schedulerFactory = lazy { ReminderScheduler(app, WorkManager.getInstance(app)) }
        modelManagerFactory = lazy { ModelManager(app, modelHttp, Dispatchers.IO, requireHttps = true) }
        modelRegistry = ModelRegistry(app.phoneBrainModelsDataStore, secretStore)
        llmModelsFactory = lazy {
            LlmModels(File(app.filesDir, "voice"), ResumableFetch(modelHttp, Dispatchers.IO), modelRegistry, Dispatchers.IO)
        }
        voiceControllerFactory?.takeIf { it.isInitialized() }?.value?.shutdown()
        voiceControllerFactory = lazy {
            VoiceController(app, modelManager, scope, onListeningStarted = ::warmPhoneBrain)
        }
        bubbleControllerFactory?.takeIf { it.isInitialized() }?.value?.detach()
        bubbleControllerFactory = lazy {
            BubbleController(
                screen = com.prajanova.agent.agent.NovaAccessibilityService.Bridge,
                apps = { appRepository.apps.value },
                launch = appLauncher::launch,
                screenTask = screenTask,
                voiceProvider = { voiceController },
                settings = { latestSettings.value },
                hasMicPermission = {
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                },
                scope = scope,
            )
        }
        synchronized(slotLock) {
            slot = null
            slotFactory = {
                val llm = LiteRtLlm(
                    LiteRtEngineFactory(File(app.cacheDir, "litertlm"), app.applicationInfo.nativeLibraryDir, llmNative),
                    llmNative,
                    options = ::brainOptions,
                    npuSoc = NpuSupport.socFor(Build.SOC_MODEL),
                )
                ModelSlot(
                    modelFile = { llmModels.readyFile(modelRegistry.active.first().id) },
                    llm = llm,
                    scope = agentScope,
                    foreground = appForeground, // read under slotLock (the getter holds it)
                    gate = { file, vision ->
                        val model = modelRegistry.models.first().firstOrNull { it.folder == file.parentFile?.name }
                            ?: modelRegistry.active.first()
                        memoryGate.check(model, file, brainOptions().contextTokens, vision)
                    },
                    onLoaded = { file, _ ->
                        val folder = file.parentFile?.name
                        val model = modelRegistry.models.first().firstOrNull { it.folder == folder }
                            ?: modelRegistry.active.first()
                        logLoadMemory(model.id, llm.sees, brainOptions().contextTokens)
                    },
                    afterFirstReply = { file, _ -> if (!llm.unloading) recordPssPeak(file, llm.sees) },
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
            notices = notices,
            screen = com.prajanova.agent.agent.NovaAccessibilityService.Bridge,
            skills = skills,
            memory = memory,
            tasks = taskScheduler,
            notes = notesRepository,
            reminders = { reminderScheduler },
            lookAtImage = { path, question ->
                try {
                    modelSlot.generate(LlmRequest(user = question, images = listOf(path), maxTokens = 16, temperature = 0.0))
                        .toList().joinToString("")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // text-only model, or the picture can't be read
                }
            },
        )
    }
}
