package com.prajanova.agent.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.prajanova.agent.platform.bubble.BubbleController
import com.prajanova.agent.core.HfTokenStore
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.SkillCatalog
import com.prajanova.agent.core.fromAssets
import com.prajanova.agent.host.apptools.notifications.NoticeStore
import com.prajanova.agent.host.phone.RealShizuku
import com.prajanova.agent.host.phone.ShizukuAccess
import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.datastore.preferences.preferencesDataStore
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.host.phone.ContactResolver
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.platform.security.KeystoreSecretStore
import com.prajanova.agent.platform.security.SecretStore
import java.time.LocalDateTime
import com.prajanova.agent.host.phone.SystemActions
import com.prajanova.agent.host.phone.ToolExecutor
import com.prajanova.agent.platform.apps.AppLauncher
import com.prajanova.agent.platform.apps.AppRepository
import com.prajanova.agent.platform.apps.LauncherAppsSource
import androidx.work.WorkManager
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.ChatMemory
import com.prajanova.agent.core.NotesRepository
import uniffi.nova_ffi.ChatsStore
import uniffi.nova_ffi.MemoryStore
import uniffi.nova_ffi.NotesStore
import uniffi.nova_ffi.TasksStore
import uniffi.nova_ffi.TracesStore
import com.prajanova.agent.platform.schedule.ReminderScheduler
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.models.ModelManager
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.PackState
import com.prajanova.agent.core.LlmModels
import com.prajanova.agent.core.ModelRegistry
import com.prajanova.agent.core.folder
import com.prajanova.agent.core.PhoneBrainSettings
import android.net.ConnectivityManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import com.prajanova.agent.platform.attach.AttachmentStore
import com.prajanova.agent.platform.attach.AttachmentTurn
import com.prajanova.agent.platform.attach.DocSearch
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.SlotState
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.LlmRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import com.prajanova.agent.core.MemoryGate
import com.prajanova.agent.core.HfCatalogRepository
import com.prajanova.agent.core.ModelSlot
import com.prajanova.agent.core.toFfi
import com.prajanova.agent.core.toFfiOptions
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.DebugAgent
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.chat.ChatViewModel

private val Application.settingsDataStore by preferencesDataStore(name = "launcher_settings")
private val Application.phoneBrainModelsDataStore by preferencesDataStore(name = "phone_brain_models")

/** Manual wiring of every singleton. Call [init] once from [NovaApp.onCreate]. */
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

    lateinit var traces: TracesStore
        private set

    /** Recent notifications, in memory; fed by [com.prajanova.agent.platform.notifications.NovaNotificationListener]. */
    val notices: NoticeStore by lazy {
        NoticeStore(enabled = {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(appContext).contains(appContext.packageName)
        }).apply { onReplied = { ruleMatcher.markOwnReply(it) } }
    }

    /** Fires message rules ("when Mom messages me") from new notifications. */
    val ruleMatcher: com.prajanova.agent.platform.schedule.RuleMatcher by lazy {
        com.prajanova.agent.platform.schedule.RuleMatcher(
            rules = { taskScheduler.messageRules },
            enqueue = { id, notice -> taskScheduler.runForMessage(id, notice) },
        )
    }

    val toolRegistry = ToolRegistry()

    /** The skills shipped in assets; a malformed one is skipped and logged. */
    val skills: SkillCatalog by lazy {
        SkillCatalog.fromAssets(
            appContext.assets,
            com.prajanova.agent.host.phone.ALL_TOOLS.map { it.spec.name }.toSet(),
        ) { Log.w("NovaSkills", it) }
    }

    lateinit var toolExecutor: ToolExecutor
        private set

    private val screenTask: ScreenTask by lazy {
        ScreenTask(
            generate = { modelSlot.generate(it) },
            screen = com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge,
            apps = { appRepository.apps.value },
            launch = appLauncher::launch,
            options = ::brainOptions,
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            progress = com.prajanova.agent.platform.accessibility.ScreenTaskState,
        )
    }

    /** Separate from [modelSlot] so startup can load the embedder without creating the LLM slot. */
    private val chatRustBrain: uniffi.nova_ffi.TurnBrain by lazy { uniffi.nova_ffi.TurnBrain() }

    /** The only brain: local parser → the active phone-brain model (or hosted model when active). */
    val phoneBrain: PhoneBrain by lazy {
        PhoneBrain(
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            apps = { appRepository.apps.value },
            registry = toolRegistry,
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            modelId = { modelRegistry.active.first().id },
            skills = skills,
            memory = memory,
            options = ::brainOptions,
            maxContextTokens = { modelRegistry.active.first().maxContextTokens },
            screenTask = screenTask,
            source = uniffi.nova_ffi.TurnSource.BRAIN,
            hostedConfig = ::hostedConfig,
            frontPackage = { com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge.frontPackage() },
            traces = traces,
            isLocked = { isKeyguardLocked(appContext) },
            allowListKeys = { alwaysAllow.keys() },
            rustBrain = chatRustBrain,
        )
    }

    /** The same model for written rule replies: no tools or skills, so it can only write words. */
    val unattendedBrain: PhoneBrain by lazy {
        PhoneBrain(
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            registry = ToolRegistry(emptyList()),
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            modelId = { modelRegistry.active.first().id },
            memory = memory,
            options = ::brainOptions,
            maxContextTokens = { modelRegistry.active.first().maxContextTokens },
            learns = false,
            source = uniffi.nova_ffi.TurnSource.TASK,
            traces = traces,
        )
    }

    /** The same model for `agent` rules: chat's tools and skills, `TurnSource.TASK`, no learning. */
    val taskBrain: PhoneBrain by lazy {
        PhoneBrain(
            slot = modelSlot,
            clock = { LocalDateTime.now() },
            apps = { appRepository.apps.value },
            registry = toolRegistry,
            trace = { if (BuildConfig.DEBUG) Log.d("NovaBrain", it) },
            modelId = { modelRegistry.active.first().id },
            skills = skills,
            memory = memory,
            options = ::brainOptions,
            maxContextTokens = { modelRegistry.active.first().maxContextTokens },
            learns = false,
            source = uniffi.nova_ffi.TurnSource.TASK,
            traces = traces,
            isLocked = { isKeyguardLocked(appContext) },
        )
    }

    /** Runs every chat turn on the phone brain. */
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            phoneBrain = phoneBrain,
            scope = agentScope,
            onTurnStarted = { TurnService.start(appContext) },
            debugLog = if (BuildConfig.DEBUG) { tag, msg -> Log.d(tag, msg) } else null,
            attachmentTurns = { attachmentTurn.about(it) },
        )
    }

    /** Pictures and documents the user attached to the chat. */
    lateinit var attachments: AttachmentStore
        private set

    private val docSearch: DocSearch by lazy {
        DocSearch(
            modelFile = { null },
            native = Dispatchers.IO.limitedParallelism(1),
            open = { error("Document search is unavailable without an embedder") },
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
    private var voiceBubbleConvJob: Job? = null

    /** Created on first use so voice runtime loads lazily on first mic tap. */
    val voiceController: VoiceController
        get() = voiceControllerFactory!!.value

    private val _bubbleConversationActive = MutableStateFlow(false)
    /** Mirrors [VoiceController.bubbleConversation] without eagerly initializing voice. */
    val bubbleConversationActive: kotlinx.coroutines.flow.StateFlow<Boolean> = _bubbleConversationActive

    private var bubbleControllerFactory: Lazy<BubbleController>? = null

    /** Floating voice bubble controller; created lazily when the bubble is shown. */
    val bubbleController: BubbleController
        get() = bubbleControllerFactory!!.value

    /** The saved ✓✓ always-allow list. */
    var alwaysAllow: com.prajanova.agent.app.flutter.AlwaysAllowStore = com.prajanova.agent.app.flutter.NoAlwaysAllow
        private set

    private var chatViewModelFactory: Lazy<ChatViewModel>? = null

    /** The single chat ViewModel shared by [MainActivity] and [bubbleController]. */
    val chatViewModel: ChatViewModel
        get() = chatViewModelFactory!!.value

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

    private val _voiceCreated = MutableStateFlow<VoiceController?>(null)
    /** The voice controller once something created it; null until then. Watching this never creates it. */
    val voiceCreated: kotlinx.coroutines.flow.StateFlow<VoiceController?> = _voiceCreated

    private val _slotCreated = MutableStateFlow<ModelSlot?>(null)
    /** The model slot once something created it; null until then. Watching this never creates it. */
    val slotCreated: kotlinx.coroutines.flow.StateFlow<ModelSlot?> = _slotCreated

    fun modelSlotIfCreated(): ModelSlot? = synchronized(slotLock) { slot }

    fun modelManagerIfCreated(): ModelManager? =
        modelManagerFactory?.takeIf { it.isInitialized() }?.value

    private val _modelManagerCreated = MutableStateFlow<ModelManager?>(null)
    /** The voice-model manager once something created it; null until then. */
    val modelManagerCreated: kotlinx.coroutines.flow.StateFlow<ModelManager?> = _modelManagerCreated

    private var phoneBrainSettingsCreated = false
    fun phoneBrainSettingsIfCreated(): PhoneBrainSettings? = if (phoneBrainSettingsCreated) phoneBrainSettings else null
    // Guarded by [slotLock] so the slot's initial foreground/bubble flags and later hooks can't interleave.
    private val slotLock = Any()
    private var appForeground = false
    private var bubbleOn = false
    private var bubbleConvOn = false
    private var slot: ModelSlot? = null
    private var slotFactory: (() -> ModelSlot)? = null

    /** True when the "Hey Nova" wake-word setting is turned on. */
    fun wakeEnabled(): Boolean = latestSettings.value.wakeWord

    fun isKeyguardLocked(context: android.content.Context): Boolean =
        context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    /** True when NovaAgent is visibly in front and the keyguard is not locked. */
    fun isWakeAppInFront(context: android.content.Context): Boolean {
        return synchronized(slotLock) { appForeground } && !isKeyguardLocked(context)
    }

    /** With wake word on, or "keep the model loaded" off, only an active bubble conversation keeps the model loaded. */
    private fun effectiveBubbleOnLocked(): Boolean =
        if (latestSettings.value.wakeWord || !latestSettings.value.keepModelLoaded) bubbleConvOn else bubbleOn

    /** Settings "voice bubble": false means the bubble never shows over other apps. */
    fun voiceBubbleEnabled(): Boolean = latestSettings.value.voiceBubble

    private fun onBubbleConversationChanged(active: Boolean) {
        _bubbleConversationActive.value = active
        synchronized(slotLock) {
            bubbleConvOn = active
            slot?.setBubbleOn(effectiveBubbleOnLocked())
        }
    }

    /**
     * The phone brain's active model on llama.cpp (Rust core). Created on first use; the model itself loads
     * lazily on the first generation. Used by [phoneBrain].
     */
    val modelSlot: ModelSlot
        get() = synchronized(slotLock) {
            slot ?: slotFactory!!().also { slot = it; _slotCreated.value = it }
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

    private val migrationNotice = MutableStateFlow<String?>(null)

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
            clearBrain = settingsRepository::clearBrainFor,
            evict = { block -> modelSlot.evict(ModelSlot.EvictReason.DELETE) { block() } },
            useModel = ::useModel,
            warmUp = { modelSlot.warmUp() },
            probeSize = llmModels::probeSize,
            memoryNeed = memoryGate::need,
            likelyTooBig = memoryGate::likelyTooBig,
            // No network info → assume metered, so the user is asked rather than charged.
            metered = { appContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true },
            scope = agentScope,
        ).also { settings ->
            phoneBrainSettingsCreated = true
            agentScope.launch {
                migrationNotice.filterNotNull().first().let(settings::showNotice)
            }
        }
    }

    /** Refuses a model load when free memory is short and checks whether a download fits the phone's RAM. */
    val memoryGate: MemoryGate by lazy {
        MemoryGate(
            availBytes = { memoryInfo().availMem },
            totalBytes = { memoryInfo().totalMem },
        )
    }

    val hfCatalog: HfCatalogRepository by lazy {
        HfCatalogRepository(
            // Bump the version whenever hf_catalog.rs filtering or features change, so old caches are ignored.
            cacheFile = File(appContext.cacheDir, "hf_catalog_v9.json"),
            scope = agentScope,
            token = { hfToken.blockingGet() },
            recommendedFile = { arch, params, files ->
                memoryGate.recommendedFile(arch, params, files)
            },
        )
    }

    /** Settings → Hugging Face token. */
    val hfToken: HfTokenStore by lazy {
        HfTokenStore(secretStore).also { store -> agentScope.launch { store.load() } }
    }

    fun totalRamBytes(): Long = memoryInfo().totalMem

    private fun memoryInfo(): ActivityManager.MemoryInfo = ActivityManager.MemoryInfo().also {
        appContext.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it)
    }

    /** Switches the active phone-brain model, unloading any currently loaded or generating model first. */
    suspend fun useModel(id: String) {
        modelSlot.evict(ModelSlot.EvictReason.SWITCH) { modelRegistry.setActive(id) }
    }

    suspend fun removeHostedConnection() {
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            secretStore.set(PhoneBrain.HOSTED_KEY_SECRET, null)
        }
        settingsRepository.clearHostedConnection()
        chats.resetHostedChats()
    }

    private suspend fun hostedConfig(): uniffi.nova_ffi.FfiHostedConfig? {
        val s = settingsRepository.settings.first()
        if (s.hostedUrl.isBlank() || s.hostedModel.isBlank()) {
            return null
        }
        val key = kotlinx.coroutines.withContext(Dispatchers.IO) {
            secretStore.get(PhoneBrain.HOSTED_KEY_SECRET)
        }
        return uniffi.nova_ffi.FfiHostedConfig(
            baseUrl = s.hostedUrl,
            model = s.hostedModel,
            apiKey = key,
        )
    }

    /** The owner's model settings, within what the active model can take (fixing any leftover over-limit value). */
    private suspend fun brainOptions(): LlmOptions {
        val active = modelRegistry.active.first()
        val raw = settingsRepository.brainFor(active.id).first()
        val fitted = raw.fitting(active.maxContextTokens)
        if (fitted != raw) settingsRepository.setBrainFor(active.id, fitted)
        return fitted
    }

    /** Saves [modelId]'s settings; a new context length or processor unloads it if it is active, so its next use loads with them. */
    suspend fun setBrainOptions(modelId: String, new: LlmOptions) {
        val maxCtx = modelRegistry.models.first().firstOrNull { it.id == modelId }?.maxContextTokens
        val clamped = new.fitting(maxCtx)
        val old = settingsRepository.brainFor(modelId).first()
        if (clamped.contextTokens == old.contextTokens && clamped.cpu == old.cpu) {
            return settingsRepository.setBrainFor(modelId, clamped)
        }
        val apply: suspend () -> Unit = {
            modelRegistry.adjustPeaks(modelId) { peak ->
                val moved = peak + (clamped.contextTokens - old.contextTokens) * LlmOptions.BYTES_PER_CONTEXT_TOKEN
                moved.takeIf { clamped.cpu == old.cpu && it > 0 }
            }
            settingsRepository.setBrainFor(modelId, clamped)
        }
        if (modelRegistry.active.first().id == modelId) {
            modelSlot.evict(ModelSlot.EvictReason.SWITCH) { apply() }
        } else {
            apply()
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

    /** [open]: start with the bubble on (shown whenever another app is in front). */
    fun attachBubbleOverlay(
        context: android.content.Context,
        open: Boolean = voiceBubbleEnabled(),
    ): com.prajanova.agent.platform.bubble.BubbleOverlayHandle =
        com.prajanova.agent.ui.bubble.BubbleOverlay(context).apply {
            if (open) {
                onAppOpened((context as? com.prajanova.agent.platform.accessibility.NovaAccessibilityService)?.frontPackage(null))
            }
        }

    /** From [MainActivity.onStop]: the phone brain unloads after 2 min in the background unless the bubble is on. */
    fun onAppBackground() = synchronized(slotLock) {
        appForeground = false
        slot?.onBackground()
    }

    /**
     * From [BubbleOverlay]: keeps the model loaded while the bubble is on.
     * While wake word is on, only an active bubble conversation keeps it loaded.
     */
    fun onBubbleChanged(on: Boolean) = synchronized(slotLock) {
        bubbleOn = on
        slot?.setBubbleOn(effectiveBubbleOnLocked())
    }

    private lateinit var appContext: Application

    fun init(app: Application) {
        appContext = app
        if (::appRepository.isInitialized) appRepository.stop()
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
        settingsRepository = SettingsRepository(app.settingsDataStore)
        settingsJob?.cancel()
        settingsJob = scope.launch {
            settingsRepository.settings.collect {
                latestSettings.value = it
                synchronized(slotLock) { slot?.setBubbleOn(effectiveBubbleOnLocked()) }
            }
        }
        attachments = AttachmentStore(app, Dispatchers.IO, onDelete = { attachmentTurn.forget(); docSearch.forget() })
            .also { store ->
                val startedAt = System.currentTimeMillis()
                scope.launch(Dispatchers.IO) { store.clearOld(startedAt) }
            }
        alwaysAllow = try {
            com.prajanova.agent.app.flutter.RustAlwaysAllow(
                uniffi.nova_ffi.AllowListStore.open(File(app.filesDir, "allow_list.db").absolutePath),
            )
        } catch (e: uniffi.nova_ffi.FfiStoreException) {
            if (BuildConfig.DEBUG) Log.w("NovaAllowList", "can't open the allow list", e)
            com.prajanova.agent.app.flutter.NoAlwaysAllow
        }
        secretStore = KeystoreSecretStore(app).also { store -> scope.launch(Dispatchers.IO) { store.clearRetired() } }
        systemActions = SystemActions(app)
        contactResolver = ContactResolver(app)
        notesRepository = NotesRepository(
            NotesStore.open(app.getDatabasePath("notes.db").absolutePath),
            System::currentTimeMillis,
        )
        memory = ChatMemory(
            MemoryStore.open(app.getDatabasePath("memory.db").absolutePath),
            generate = { modelSlot.generate(it) },
            scope = agentScope,
            clock = System::currentTimeMillis,
            log = { if (BuildConfig.DEBUG) Log.d("NovaMemory", it) },
        )
        chats = ChatStore(
            ChatsStore.open(app.getDatabasePath("chats.db").absolutePath),
            clock = System::currentTimeMillis,
            log = { if (BuildConfig.DEBUG) Log.d("NovaChats", it) },
        )
        traces = TracesStore.open(
            app.getDatabasePath("traces.db").absolutePath,
            if (BuildConfig.DEBUG) 16_000u else 300u,
            if (BuildConfig.DEBUG) 8765u else null,
        )
        taskScheduler = TaskScheduler(
            app,
            TasksStore.open(app.getDatabasePath("tasks.db").absolutePath),
            clock = { LocalDateTime.now() },
        )
        schedulerFactory = lazy { ReminderScheduler(app, WorkManager.getInstance(app)) }
        modelManagerFactory = lazy {
            ModelManager(app, Dispatchers.IO, requireHttps = true).also { _modelManagerCreated.value = it }
        }
        scope.launch(Dispatchers.IO) {
            ModelManager.deleteLegacy(app.filesDir)
            // Start voice pack initialization early so the state is ready before the first bubble tap.
            modelManager.pack
            if (LlmModels.deleteLegacyLitertlm(app.filesDir)) {
                migrationNotice.value = LlmModels.LLAMACPP_MIGRATION_NOTICE
            }
        }
        modelRegistry = ModelRegistry(app.phoneBrainModelsDataStore, secretStore)
        modelRegistry.isInstalled = { id -> llmModels.readyFile(id) != null }
        llmModelsFactory = lazy {
            LlmModels(
                File(app.filesDir, "voice"),
                modelRegistry,
                Dispatchers.IO,
                notifier = AndroidModelDownloadNotifier(app),
            )
        }
        voiceBubbleConvJob?.cancel()
        voiceBubbleConvJob = null
        _bubbleConversationActive.value = false
        synchronized(slotLock) { bubbleConvOn = false }
        voiceControllerFactory?.takeIf { it.isInitialized() }?.value?.shutdown()
        voiceControllerFactory = lazy {
            VoiceController(app, modelManager, scope, onListeningStarted = ::warmPhoneBrain).also { vc ->
                _voiceCreated.value = vc
                voiceBubbleConvJob?.cancel()
                voiceBubbleConvJob = scope.launch {
                    vc.bubbleConversation.collect(::onBubbleConversationChanged)
                }
            }
        }
        chatViewModelFactory = lazy {
            ChatViewModel(
                settingsRepository = settingsRepository,
                toolExecutor = toolExecutor,
                engine = turnEngine,
                phoneBrainMissing = phoneBrainMissing,
                useDefaultModel = { useModel(BuiltInModels.DEFAULT.id) },
                attachments = attachments,
                chatStore = chats,
                alwaysLabelFor = { call -> alwaysAllow.labelFor(call) },
                digestFor = { _ ->
                    if (!notices.enabled()) emptyList()
                    else com.prajanova.agent.host.apptools.notifications.Digest.build(notices.recent(null, 50))
                },
            )
        }
        bubbleControllerFactory?.takeIf { it.isInitialized() }?.value?.detach()
        bubbleControllerFactory = lazy {
            BubbleController(
                chat = chatViewModel,
                voiceProvider = { voiceController },
                hasMicPermission = {
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                },
                isVoicePackReady = { modelManager.packState() is PackState.Ready },
                scope = scope,
                voiceSession = object : com.prajanova.agent.platform.bubble.VoiceSession {
                    override fun begin() = VoiceService.start(appContext)
                    override fun end() {
                        if (!wakeEnabled()) VoiceService.stop(appContext)
                    }
                },
                allow = { alwaysAllow },
            )
        }
        synchronized(slotLock) {
            slot = null
            _slotCreated.value = null
            slotFactory = {
                ModelSlot(
                    modelFile = { llmModels.readyFile(modelRegistry.active.first().id) },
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
                        logLoadMemory(model.id, false, brainOptions().contextTokens)
                    },
                    afterFirstReply = { file, _ -> recordPssPeak(file, false) },
                    loadOptions = { toFfiOptions(brainOptions(), modelRegistry.active.first().maxContextTokens) },
                ).also { if (effectiveBubbleOnLocked()) it.setBubbleOn(true) }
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
            screen = com.prajanova.agent.platform.accessibility.NovaAccessibilityService.Bridge,
            skills = skills,
            memory = memory,
            tasks = taskScheduler,
            notes = notesRepository,
            reminders = { reminderScheduler },
            isLocked = { isKeyguardLocked(appContext) },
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
        startEmbedder(app)
    }

    private fun startEmbedder(app: Application) {
        agentScope.launch(Dispatchers.IO) {
            try {
                val model = com.prajanova.agent.core.copyAssetIfChanged(
                    app.assets,
                    com.prajanova.agent.core.EMBED_ASSET,
                    File(File(app.filesDir, "embed"), com.prajanova.agent.core.EMBED_FILE),
                )
                val cache = app.getDatabasePath(com.prajanova.agent.core.EMBED_CACHE_FILE)
                cache.parentFile?.mkdirs()
                chatRustBrain.setEmbedderModel(
                    path = model.absolutePath,
                    cachePath = cache.absolutePath,
                    specs = toolRegistry.specs.map { it.toFfi() },
                    skills = skills.skills.map { it.toFfi() },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w("NovaEmbed", "Embedding search unavailable", e)
            }
        }
    }
}
