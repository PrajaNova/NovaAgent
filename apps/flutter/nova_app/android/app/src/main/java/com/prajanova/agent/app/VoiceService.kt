package com.prajanova.agent.app

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.R
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService
import com.prajanova.agent.voice.audio.MicCapture
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.vad.SileroVad
import com.prajanova.agent.voice.wake.PauseReason
import com.prajanova.agent.voice.wake.SherpaKeywordEngine
import com.prajanova.agent.voice.wake.WakeGate
import com.prajanova.agent.voice.wake.WakeListener
import com.prajanova.agent.voice.wake.WakeRawRing
import com.prajanova.agent.voice.wake.WakeState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service of type `microphone` that keeps the bubble conversation listening after
 * NovaAgent moves to the background, and—when the "Hey Nova" setting is on and both KWS and VAD
 * models are ready—keeps [WakeListener] running between conversations.
 */
class VoiceService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wakeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val mainHandler = Handler(Looper.getMainLooper())

    private var inForeground = false
    private var wakeMode = false
    private var wakeState = WakeState.Off
    private var wakeListener: WakeListener? = null
    private var wakeStateJob: Job? = null
    private var wakeModelDirs: Pair<File, File>? = null
    private var bubbleObserverJob: Job? = null
    private var syncJob: Job? = null

    private val wakeRouter by lazy {
        WakeRouter(
            isAppInFront = { AppGraph.isWakeAppInFront(this) },
            startTalk = { AppGraph.voiceController.startTalkMode() },
            showBubble = { NovaAccessibilityService.Bridge.showBubbleForWake() },
            startBubble = { AppGraph.bubbleController.startConversation() },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        bubbleObserverJob = serviceScope.launch {
            AppGraph.bubbleConversationActive.collect {
                if (inForeground) updateNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TURN_OFF -> {
                Log.i(WAKE_TAG, "action=turn_off")
                stopWakeMode()
                AppGraph.bubbleControllerIfCreated()?.stop()
                AppGraph.bgScope.launch { AppGraph.settingsRepository.setWakeWord(false) }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                Log.i(TAG, "action=stop")
                AppGraph.bubbleControllerIfCreated()?.stop()
                if (!wakeMode && !AppGraph.wakeEnabled()) {
                    stopSelf(startId)
                } else if (inForeground) {
                    updateNotification()
                }
                return START_NOT_STICKY
            }
        }

        if (!inForeground) {
            wakeMode = AppGraph.wakeEnabled()
            val ok = enterForeground()
            Log.i(TAG, "startForeground=${if (ok) "ok" else "failed"}")
            if (!ok) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            inForeground = true
        }

        syncJob?.cancel()
        syncJob = serviceScope.launch {
            val wakeOn = AppGraph.settingsRepository.settings.first().wakeWord
            if (!wakeOn) {
                stopWakeMode()
                updateNotification()
                return@launch
            }
            val kwsDir = AppGraph.modelManager.ready(VoiceModelId.KWS_EN)
            val vadDir = AppGraph.modelManager.ready(VoiceModelId.VAD)
            if (kwsDir != null && vadDir != null) {
                startWakeMode(kwsDir, vadDir)
            } else {
                Log.i(WAKE_TAG, "wake models not ready (kws=${kwsDir != null} vad=${vadDir != null}); conversation-only")
                stopWakeMode()
            }
            updateNotification()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        syncJob?.cancel()
        syncJob = null
        bubbleObserverJob?.cancel()
        bubbleObserverJob = null
        stopWakeMode()
        serviceScope.cancel()
        wakeScope.cancel()
        inForeground = false
        super.onDestroy()
    }

    private fun startWakeMode(kwsDir: File, vadDir: File) {
        val dirs = kwsDir to vadDir
        if (wakeListener != null && wakeModelDirs == dirs) {
            wakeMode = true
            return
        }
        stopWakeMode()
        val appContext = applicationContext
        val rawRing = if (BuildConfig.DEBUG) WakeRawRing(WAKE_SAMPLE_RATE * WAKE_RAW_SECONDS) else null
        val listener = WakeListener(
            scope = wakeScope,
            micFactory = {
                MicCapture(
                    context = appContext,
                    echoCancel = false,
                    noiseReduction = false,
                    framesPerRead = WAKE_FRAMES_PER_READ,
                )
            },
            gateFactory = {
                val keywordsFile = ensureKeywordsFile(appContext)
                var gateRef: WakeGate? = null
                WakeGate(
                    vad = SileroVad(vadDir),
                    kws = SherpaKeywordEngine(kwsDir, keywordsFile),
                    onSegment = if (BuildConfig.DEBUG) {
                        { samples -> dumpWakeSegment(appContext, samples, gateRef?.lastSegmentHit == true) }
                    } else {
                        null
                    },
                ).also { gateRef = it }
            },
            pauseSignals = buildPauseSignals(appContext),
            onWake = {
                Log.i(WAKE_TAG, "wake hit")
                mainHandler.post { wakeRouter.onWake() }
            },
            idleUnload = {
                AppGraph.voiceControllerIfCreated()?.engines?.releaseIdleSpeech()
            },
            statsLog = if (BuildConfig.DEBUG) {
                { s ->
                    Log.d(
                        WAKE_TAG,
                        String.format(
                            Locale.US,
                            "wake stats frames=%d loud=%d speech=%d segments=%d kws=%d peakRms=%.4f floor=%.4f",
                            s.frames,
                            s.loudFrames,
                            s.speechFrames,
                            s.segments,
                            s.kwsFrames,
                            s.peakRms,
                            s.floor,
                        ),
                    )
                }
            } else {
                null
            },
            timingLog = if (BuildConfig.DEBUG) {
                { msg -> Log.d(AgentEngine.TIMING_LOG_TAG, msg) }
            } else {
                null
            },
            rawTap = rawRing?.let { ring -> { frame -> ring.append(frame) } },
        )
        wakeRawRing = rawRing
        wakeListener = listener
        wakeModelDirs = dirs
        wakeMode = true
        wakeState = WakeState.Waiting
        wakeStateJob = serviceScope.launch {
            listener.state.collect { state ->
                wakeState = state
                Log.i(WAKE_TAG, "wake state=$state")
                if (inForeground) updateNotification()
            }
        }
        listener.start()
        Log.i(WAKE_TAG, "wake listener started")
    }

    private fun stopWakeMode() {
        wakeStateJob?.cancel()
        wakeStateJob = null
        wakeListener?.stop()
        wakeListener = null
        wakeRawRing = null
        wakeModelDirs = null
        wakeMode = false
        wakeState = WakeState.Off
    }

    private fun buildPauseSignals(context: Context): Flow<PauseReason?> = combine(
        callPauseFlow(context),
        MicOwner.shared.owner,
        powerSaveFlow(context),
        screenOffFlow(context),
        AppGraph.settingsRepository.settings.map { it.wakeScreenOff }.distinctUntilChanged(),
    ) { inCallOrComm, micOwner, powerSave, screenOff, allowScreenOff ->
        val callPause = inCallOrComm && micOwner != MicOwner.Who.VOICE
        when {
            callPause -> PauseReason.Call
            powerSave -> PauseReason.BatterySaver
            screenOff && !allowScreenOff -> PauseReason.ScreenOff
            else -> null
        }
    }.distinctUntilChanged()

    private fun callPauseFlow(context: Context): Flow<Boolean> = callbackFlow {
        val am = context.getSystemService(AudioManager::class.java)
        fun isCallMode(mode: Int?): Boolean =
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        trySend(isCallMode(am?.mode))
        val listener = AudioManager.OnModeChangedListener { mode ->
            trySend(isCallMode(mode))
        }
        am?.addOnModeChangedListener(Executor { it.run() }, listener)
        awaitClose {
            am?.removeOnModeChangedListener(listener)
        }
    }.distinctUntilChanged()

    private fun powerSaveFlow(context: Context): Flow<Boolean> = callbackFlow {
        val pm = context.getSystemService(PowerManager::class.java)
        trySend(pm?.isPowerSaveMode == true)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                trySend(pm?.isPowerSaveMode == true)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    }.distinctUntilChanged()

    private fun screenOffFlow(context: Context): Flow<Boolean> = callbackFlow {
        val pm = context.getSystemService(PowerManager::class.java)
        trySend(pm?.isInteractive == false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> trySend(true)
                    Intent.ACTION_SCREEN_ON -> trySend(false)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    }.distinctUntilChanged()

    private fun enterForeground(): Boolean = try {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Foreground start not allowed", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Foreground start refused", e)
        false
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun notificationTitle(): String = when {
        !wakeMode -> TITLE_LISTENING
        AppGraph.bubbleConversationActive.value -> TITLE_LISTENING
        wakeState == WakeState.Paused -> TITLE_WAKE_PAUSED
        else -> TITLE_WAKE_WAITING
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val actionIntent = Intent(this, VoiceService::class.java)
            .setAction(if (wakeMode) ACTION_TURN_OFF else ACTION_STOP)
        val actionPending = PendingIntent.getService(
            this,
            if (wakeMode) 2 else 1,
            actionIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val actionLabel = if (wakeMode) ACTION_TURN_OFF_LABEL else ACTION_STOP_LABEL
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(notificationTitle())
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, actionLabel, actionPending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val TAG = "NovaVoiceService"
        private const val WAKE_TAG = "NovaWake"
        private const val CHANNEL_ID = "voice_conversation"
        private const val CHANNEL_NAME = "Voice listening"
        private const val NOTIFICATION_ID = 4202
        private const val TITLE_LISTENING = "NovaAgent is listening"
        private const val TITLE_WAKE_WAITING = "Listening for Hey Nova"
        private const val TITLE_WAKE_PAUSED = "Hey Nova paused"
        private const val ACTION_STOP_LABEL = "Stop"
        private const val ACTION_TURN_OFF_LABEL = "Turn off"
        private const val WAKE_FRAMES_PER_READ = 8
        private const val WAKE_SAMPLE_RATE = 16_000
        private const val WAKE_RAW_SECONDS = 60
        private const val WAKE_DUMP_DIR = "wake_dump"
        private const val WAKE_DUMP_MAX_FILES = 10
        private const val KEYWORDS_ASSET = "wake/keywords.txt"
        private const val KEYWORDS_FILE = "voice/kws_keywords.txt"
        const val ACTION_STOP = "com.prajanova.agent.voice.STOP"
        const val ACTION_TURN_OFF = "com.prajanova.agent.voice.TURN_OFF"

        @Volatile
        private var wakeRawRing: WakeRawRing? = null
        private val wakeDumpSeq = AtomicInteger(0)
        private val wakeDumpDispatcher = Dispatchers.IO.limitedParallelism(1)

        internal fun dumpRawWake(context: Context): File? {
            if (!BuildConfig.DEBUG) return null
            val samples = wakeRawRing?.snapshot()
            if (samples == null || samples.isEmpty()) {
                Log.i(WAKE_TAG, "wake raw dump path=none seconds=0.00")
                return null
            }
            val dir = File(context.cacheDir, WAKE_DUMP_DIR).apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "raw_$stamp.wav")
            file.writeBytes(encodeWavPcm16(samples, WAKE_SAMPLE_RATE))
            val seconds = samples.size.toDouble() / WAKE_SAMPLE_RATE
            Log.i(WAKE_TAG, String.format(Locale.US, "wake raw dump path=%s seconds=%.2f", file.absolutePath, seconds))
            return file
        }

        private fun dumpWakeSegment(context: Context, samples: FloatArray, hit: Boolean) {
            val n = wakeDumpSeq.incrementAndGet()
            val ms = samples.size * 1000L / WAKE_SAMPLE_RATE
            val cacheDir = context.cacheDir
            AppGraph.bgScope.launch(wakeDumpDispatcher) {
                runCatching {
                    val dir = File(cacheDir, WAKE_DUMP_DIR)
                    dir.mkdirs()
                    File(dir, "seg_$n.wav").writeBytes(encodeWavPcm16(samples, WAKE_SAMPLE_RATE))
                    pruneWakeDumps(dir)
                    Log.d(WAKE_TAG, "wake segment n=$n ms=$ms hit=$hit")
                }.onFailure { err ->
                    Log.w(WAKE_TAG, "wake segment dump failed n=$n", err)
                }
            }
        }

        internal fun pruneWakeDumps(dir: File, maxFiles: Int = WAKE_DUMP_MAX_FILES) {
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("seg_") && f.name.endsWith(".wav") }
                ?.sortedWith(
                    compareBy<File> { it.lastModified() }
                        .thenBy { it.name.removePrefix("seg_").removeSuffix(".wav").toIntOrNull() ?: Int.MAX_VALUE },
                )
                .orEmpty()
            if (files.size > maxFiles) {
                files.take(files.size - maxFiles).forEach { it.delete() }
            }
        }

        private fun encodeWavPcm16(samples: FloatArray, sampleRate: Int): ByteArray {
            val dataBytes = samples.size * 2
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
            buf.putInt(36 + dataBytes)
            buf.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
            buf.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
            buf.putInt(16)
            buf.putShort(1)
            buf.putShort(1)
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 2)
            buf.putShort(2)
            buf.putShort(16)
            buf.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
            buf.putInt(dataBytes)
            for (s in samples) {
                buf.putShort((s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
            }
            return buf.array()
        }

        internal fun ensureKeywordsFile(context: Context): File {
            val dest = File(context.filesDir, KEYWORDS_FILE)
            val bytes = context.assets.open(KEYWORDS_ASSET).use { it.readBytes() }
            val unchanged = dest.isFile && dest.readBytes().contentEquals(bytes)
            if (!unchanged) {
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(dest)) {
                    dest.writeBytes(bytes)
                    tmp.delete()
                }
            }
            return dest
        }

        /** Starts the microphone foreground service; logs and no-ops if Android refuses. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, VoiceService::class.java))
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Can't start the voice service now", e)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Can't start the voice service now", e)
            }
        }

        /** Stops the microphone foreground service if running. */
        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
