package dev.draco.launcher

import android.app.Application
import androidx.datastore.preferences.preferencesDataStore
import dev.draco.launcher.agent.exec.ContactResolver
import dev.draco.launcher.agent.CommandRouter
import dev.draco.launcher.agent.LocalParser
import dev.draco.launcher.agent.ModelBackend
import dev.draco.launcher.agent.NanoModel
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.cloud.ClaudeBackend
import dev.draco.launcher.agent.cloud.GeminiBackend
import dev.draco.launcher.agent.nano.NanoBackend
import dev.draco.launcher.security.ApiKeyStore
import dev.draco.launcher.security.KeystoreApiKeyStore
import dev.draco.launcher.settings.CloudProvider
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    lateinit var apiKeyStore: ApiKeyStore
        private set

    /** Only built when Gemini is first used. */
    private val geminiHttp: OkHttpClient by lazy {
        OkHttpClient.Builder().callTimeout(CLOUD_TIMEOUT_S, TimeUnit.SECONDS).build()
    }

    private val cloudLock = Mutex()
    private var cachedCloud: Triple<CloudProvider, String, ModelBackend>? = null

    /**
     * The backend for the configured cloud provider, or null unless the provider is not NONE, "use cloud" is on
     * and a key is stored. Cached per provider + key; the Anthropic client itself is built on its first request.
     */
    suspend fun cloudBackend(): ModelBackend? {
        val s = settingsRepository.settings.first()
        val provider = s.cloudProvider
        if (provider == CloudProvider.NONE || !s.useCloud) return null
        val key = withContext(Dispatchers.IO) { apiKeyStore.get(provider) }?.takeIf { it.isNotBlank() } ?: return null
        return cloudLock.withLock {
            cachedCloud?.takeIf { it.first == provider && it.second == key }?.third
                ?: createCloud(provider, key).also { cachedCloud = Triple(provider, key, it) }
        }
    }

    private fun createCloud(provider: CloudProvider, key: String): ModelBackend = when (provider) {
        CloudProvider.GEMINI -> GeminiBackend(geminiHttp, key, toolRegistry)
        CloudProvider.CLAUDE -> ClaudeBackend({ ClaudeBackend.client(key, Duration.ofSeconds(CLOUD_TIMEOUT_S)) }, toolRegistry)
        CloudProvider.NONE -> error("no cloud provider")
    }

    private const val CLOUD_TIMEOUT_S = 15L

    private var schedulerFactory: Lazy<ReminderScheduler>? = null

    /** Created on first use so WorkManager is not touched during app startup. */
    val reminderScheduler: ReminderScheduler
        get() = schedulerFactory!!.value

    fun init(app: Application) {
        if (::appRepository.isInitialized) appRepository.stop()
        if (::appIconLoader.isInitialized) appIconLoader.stopObserving()
        cachedCloud = null
        appRepository = AppRepository(LauncherAppsSource(app), scope, Dispatchers.IO)
        appLauncher = AppLauncher(app)
        settingsRepository = SettingsRepository(app.settingsDataStore)
        launchStats = LaunchStats(app.launchStatsDataStore)
        appIconLoader = AppIconLoader(app).also { it.startObserving() }
        apiKeyStore = KeystoreApiKeyStore(app)
        systemActions = SystemActions(app)
        contactResolver = ContactResolver(app)
        notesRepository = NotesRepository(
            Room.databaseBuilder(app, NotesDb::class.java, "notes.db").build().dao(),
            System::currentTimeMillis,
        )
        schedulerFactory = lazy { ReminderScheduler(WorkManager.getInstance(app)) }
        toolExecutor = ToolExecutor(
            context = app,
            registry = toolRegistry,
            apps = appRepository,
            appActions = appLauncher,
            contacts = contactResolver,
            system = systemActions,
            notes = notesRepository,
            reminders = { reminderScheduler },
        )
    }
}
