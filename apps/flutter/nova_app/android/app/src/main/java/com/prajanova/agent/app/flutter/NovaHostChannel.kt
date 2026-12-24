package com.prajanova.agent.app.flutter

import android.app.Activity
import android.util.Log
import com.prajanova.agent.BuildConfig
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/** A NovaHost error: Dart sees `PlatformException(code, message)`. */
internal class HostException(val code: String, message: String) : Exception(message)

internal typealias HostArgs = Map<String, Any?>
internal typealias HostMethod = suspend (HostArgs) -> Any?
internal typealias HostTopic = (HostArgs) -> Flow<Any?>

/** One area of NovaHost: its methods and watchable topics (SPEC.md "Methods" and "Event topics"). */
internal interface HostBridge {
    val methods: Map<String, HostMethod>
    val topics: Map<String, HostTopic>
}

/** What the channel needs from the [Activity] on screen: its result launchers and itself as a Context. */
internal interface HostActivity {
    val activity: Activity

    /** Asks for one runtime permission and returns whether it was granted. */
    suspend fun requestPermission(permission: String): Boolean

    suspend fun requestPermissions(permissions: Array<String>): Map<String, Boolean>

    /** Asks for [permission] for a turn's card; the result goes to `vm.onPermissionResult`, also after process death. */
    fun requestTurnPermission(turnId: Long, permission: String)

    /** Opens the photo picker / document picker / camera; true when something was picked and handed to the chat. */
    suspend fun pickPhoto(): Boolean
    suspend fun pickFile(): Boolean
    suspend fun takePicture(): Boolean

    fun shouldShowRationale(permission: String): Boolean

    /** The voice controller needs the mic: ask, and give the answer to `VoiceController.onMicPermissionResult`. */
    fun requestVoiceMic()
}

/**
 * The `nova/host` MethodChannel and the `nova/host/events` EventChannel. Methods run on the main thread in [scope];
 * a watched topic's Flow is collected on Main only while it is watched, and each value goes out as
 * `{topic, sub, data}`. Watches made before Dart listens to the EventChannel start when it does.
 */
internal class NovaHostChannel(
    messenger: BinaryMessenger,
    bridges: List<HostBridge>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val methods: Map<String, HostMethod> = bridges.flatMap { it.methods.entries }.associate { it.key to it.value }
    private val topics: Map<String, HostTopic> = bridges.flatMap { it.topics.entries }.associate { it.key to it.value }

    private class Sub(val topic: String, val args: HostArgs, var job: Job? = null)

    private val subs = LinkedHashMap<Long, Sub>()
    private var nextSub = 1L
    private var sink: EventChannel.EventSink? = null

    init {
        MethodChannel(messenger, METHODS).setMethodCallHandler(::onMethodCall)
        EventChannel(messenger, EVENTS).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                sink = events
                subs.forEach { (id, sub) -> start(id, sub) }
            }

            override fun onCancel(arguments: Any?) {
                sink = null
                subs.values.forEach { it.job?.cancel(); it.job = null }
            }
        })
    }

    private fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        @Suppress("UNCHECKED_CAST")
        val args = (call.arguments as? Map<String, Any?>).orEmpty()
        when (call.method) {
            "watch", "host.watch" -> {
                val topic = args["topic"] as? String
                if (topic == null || topic !in topics) {
                    result.error("unknownTopic", "No topic $topic", null)
                    return
                }
                @Suppress("UNCHECKED_CAST")
                val topicArgs = (args["args"] as? Map<String, Any?>).orEmpty()
                val id = nextSub++
                val sub = Sub(topic, topicArgs)
                subs[id] = sub
                if (sink != null) start(id, sub)
                result.success(id)
                return
            }
            "unwatch", "host.unwatch" -> {
                val id = (args["subId"] as? Number)?.toLong()
                subs.remove(id)?.job?.cancel()
                result.success(null)
                return
            }
        }
        val method = methods[call.method]
        if (method == null) {
            result.notImplemented()
            return
        }
        scope.launch {
            try {
                result.success(method(args))
            } catch (e: CancellationException) {
                result.error("cancelled", e.message, null)
                throw e
            } catch (e: HostException) {
                result.error(e.code, e.message, null)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w(TAG, "${call.method} failed", e)
                result.error("failed", e.message ?: e.javaClass.simpleName, null)
            }
        }
    }

    private fun start(id: Long, sub: Sub) {
        if (sub.job?.isActive == true) return
        val flow = topics[sub.topic]?.invoke(sub.args) ?: return
        sub.job = scope.launch {
            try {
                flow.collect { data ->
                    if (subs[id] === sub) sink?.success(mapOf("topic" to sub.topic, "sub" to id, "data" to data))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w(TAG, "topic ${sub.topic} failed", e)
                sink?.error("topicFailed", "${sub.topic}: ${e.message}", id)
            }
        }
    }

    companion object {
        const val METHODS = "nova/host"
        const val EVENTS = "nova/host/events"
        private const val TAG = "NovaHost"

        /** Runs [block]'s upstream off the main thread; the channel still collects on Main. */
        fun <T> Flow<T>.offMain(): Flow<T> = flowOn(Dispatchers.Default)
    }
}

internal fun HostArgs.str(key: String): String =
    this[key] as? String ?: throw HostException("badArgs", "Missing $key")

internal fun HostArgs.strOrNull(key: String): String? = this[key] as? String

internal fun HostArgs.long(key: String): Long =
    longOrNull(key) ?: throw HostException("badArgs", "Missing $key")

internal fun HostArgs.longOrNull(key: String): Long? = when (val v = this[key]) {
    is Number -> v.toLong()
    is String -> v.trim().toLongOrNull()
    else -> null
}

internal fun HostArgs.bool(key: String): Boolean =
    this[key] as? Boolean ?: throw HostException("badArgs", "Missing $key")

@Suppress("UNCHECKED_CAST")
internal fun HostArgs.map(key: String): HostArgs =
    this[key] as? Map<String, Any?> ?: throw HostException("badArgs", "Missing $key")
