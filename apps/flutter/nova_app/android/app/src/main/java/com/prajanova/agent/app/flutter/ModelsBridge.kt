package com.prajanova.agent.app.flutter

import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.AddResult
import com.prajanova.agent.core.HfCatalogEntry
import com.prajanova.agent.core.HfFileInfoUpdate
import com.prajanova.agent.core.HfQuery
import com.prajanova.agent.core.HfSort
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.TokenChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * `models.*`, `hf.*` and `hfToken.*` over [com.prajanova.agent.core.PhoneBrainSettings], the Hugging Face catalog and
 * [com.prajanova.agent.core.MemoryGate]. Tokens only ever go in; Dart sees `hasToken` / `isSet`.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ModelsBridge : HostBridge {
    private val brain get() = AppGraph.phoneBrainSettings
    private val hf get() = AppGraph.hfCatalog
    private val prefetch = HfPrefetcher()

    override val methods: Map<String, HostMethod> = mapOf(
        "models.download" to { a -> brain.onDownload(a.str("id")); null },
        "models.cancel" to { a -> brain.onCancel(a.str("id")); null },
        "models.delete" to { a -> brain.onDelete(a.str("id")); null },
        "models.use" to { a -> brain.onUse(a.str("id")); null },
        "models.load" to { a -> brain.onLoad(a.str("id")); null },
        "models.confirmPrompt" to { _ -> brain.onConfirmDownload(); null },
        "models.dismissPrompt" to { _ -> brain.onDismissPrompt(); null },
        "models.confirmRemove" to { _ -> brain.onConfirmRemove(); null },
        "models.add" to { a ->
            when (
                val r = brain.onAdd(
                    url = a.str("url"),
                    name = a.strOrNull("name"),
                    token = a.strOrNull("token"),
                    minRamGb = a.longOrNull("minRamGb")?.toInt(),
                    sizeBytes = a.longOrNull("sizeBytes"),
                    sha256 = a.strOrNull("sha256"),
                    maxContextTokens = a.longOrNull("maxContextTokens")?.toInt(),
                )
            ) {
                is AddResult.Added -> mapOf("added" to HostCodec.model(r.model))
                is AddResult.Invalid -> mapOf("invalid" to r.reason)
            }
        },
        "models.edit" to { a ->
            val token = a.map("token")
            val change = when {
                token["clear"] == true -> TokenChange.Clear
                token["set"] is String -> TokenChange.Set(token["set"] as String)
                else -> TokenChange.Keep
            }
            brain.onEdit(a.str("id"), a.str("name"), change)
            null
        },
        "models.remove" to { a -> brain.onRemove(a.str("id")); null },
        "models.options.get" to { a ->
            val id = a.str("id")
            val model = model(id)
            val o = AppGraph.settingsRepository.brainFor(id).first().fitting(model?.maxContextTokens)
            mapOf(
                "contextTokens" to o.contextTokens.toLong(),
                "cpu" to o.cpu,
                "temperature" to o.temperature,
                "thinkingTokens" to o.thinkingTokens.toLong(),
                "min" to LlmOptions.MIN_CONTEXT_TOKENS.toLong(),
                "max" to LlmOptions.maxContext(model?.maxContextTokens).toLong(),
            )
        },
        "models.options.set" to { a ->
            AppGraph.setBrainOptions(
                a.str("id"),
                LlmOptions(
                    contextTokens = a.long("contextTokens").toInt(),
                    cpu = a.bool("cpu"),
                    temperature = (a["temperature"] as Number).toDouble(),
                    thinkingTokens = a.long("thinkingTokens").toInt(),
                ),
            )
            null
        },
        "models.memoryCheck" to { a -> memoryCheck(a) },
        "hf.ensureLoaded" to { _ -> hf.ensureLoaded(); null },
        "hf.refresh" to { _ -> hf.refresh(); null },
        "hf.loadMore" to { _ -> hf.loadMore(); null },
        "hf.search" to { a ->
            hf.search(
                HfQuery(
                    text = a.strOrNull("text").orEmpty(),
                    sort = a.strOrNull("sort")?.let { s -> HfSort.entries.firstOrNull { it.name == s } } ?: HfSort.Trending,
                    author = a.strOrNull("author"),
                    maxParameters = a.longOrNull("maxParameters"),
                    recommendedOnly = a["recommendedOnly"] as? Boolean ?: false,
                ),
            )
            null
        },
        "hf.chooseFile" to { a -> hf.chooseFile(a.str("id"), a.str("fileName")); null },
        "hf.lookupRepo" to { a -> hf.lookupRepo(a.str("repoId"))?.let(HostCodec::hfEntry) },
        "hf.fetchFileInfo" to { a -> hf.fetchFileInfo(a.str("id"))?.let(HostCodec::hfEntry) },
        "hf.prefetchFileInfo" to { a ->
            @Suppress("UNCHECKED_CAST")
            val ids = (a["ids"] as? List<String>).orEmpty()
            val entries = ids.mapNotNull { id ->
                hf.state.value.entries.firstOrNull { it.id == id } ?: hf.cachedEntry(id)
            }
            prefetch.request(entries)
            null
        },
        "hfToken.set" to { a -> AppGraph.hfToken.set(a.strOrNull("token")); null },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        "models.rows" to { _ -> brain.rows.map { rows -> rows.map(HostCodec::row) } },
        // Never creates the slot: "Unloaded" until something loads a model.
        "models.slot" to { _ ->
            AppGraph.slotCreated.flatMapLatest { slot ->
                val settings = if (slot != null) AppGraph.phoneBrainSettingsIfCreated() else null
                if (settings == null) {
                    flowOf(HostCodec.slot(null, "Not loaded"))
                } else {
                    combine(settings.slot, settings.status) { s, status -> HostCodec.slot(s, status) }
                }
            }
        },
        "models.loadingIds" to { _ -> brain.loadingIds.map { it.toList() } },
        "models.prompt" to { _ -> brain.prompt.map(HostCodec::prompt) },
        "models.notice" to { _ -> brain.notice },
        "hf.state" to { _ -> hf.state.map(HostCodec::hfState) },
        "hfToken.isSet" to { _ -> AppGraph.hfToken.isSet },
    )

    private suspend fun model(id: String): LlmModel? = AppGraph.modelRegistry.models.first().firstOrNull { it.id == id }

    private suspend fun memoryCheck(a: HostArgs): HostMap {
        val id = a.str("id")
        val gate = AppGraph.memoryGate
        val model = model(id) ?: hf.cachedEntry(id)?.toLlmModel() ?: throw HostException("notFound", "No model $id")
        val context = a.long("contextTokens").toInt()
        val size = a.longOrNull("sizeBytes") ?: model.sizeBytes ?: 0L
        val saved = AppGraph.settingsRepository.brainFor(id).first().fitting(model.maxContextTokens)
        // A measured peak moves with the context, as Model settings showed it.
        val adjusted = model.measuredPeakBytes?.let { peak ->
            val moved = peak + (context - saved.contextTokens) * LlmOptions.BYTES_PER_CONTEXT_TOKEN
            model.copy(measuredPeakBytes = moved.takeIf { it > 0L })
        } ?: model
        return mapOf(
            "fits" to gate.fits(adjusted, context, size),
            "needBytes" to gate.need(adjusted, size, context),
            "likelyTooBig" to gate.likelyTooBig(model, size),
            "belowMinRam" to gate.belowMinRam(model),
            "freeBytes" to gate.freeBytes(),
        )
    }
}

/**
 * Looks up file sizes for the catalog rows the UI shows (moved native from the Compose Marketplace): at most 3 at
 * once, results applied in batches, and a file that failed once isn't asked again.
 */
internal class HfPrefetcher(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
    private val failed = HashSet<String>()
    private val inFlight = HashSet<String>()
    private val semaphore = Semaphore(3)
    private val results = Channel<HfFileInfoUpdate>(Channel.UNLIMITED)

    init {
        scope.launch {
            while (true) {
                val first = results.receive()
                delay(BATCH_MS)
                val batch = mutableListOf(first)
                while (true) batch += results.tryReceive().getOrNull() ?: break
                AppGraph.hfCatalog.applyFileInfos(batch)
            }
        }
    }

    fun request(entries: List<HfCatalogEntry>) {
        for (entry in entries) {
            if (entry.sizeBytes != null) continue
            val key = "${entry.id}:${entry.fileName}"
            synchronized(this) {
                if (key in failed || key in inFlight) return@synchronized null
                inFlight += key
                Unit
            } ?: continue
            scope.launch {
                try {
                    val update = semaphore.withPermit { AppGraph.hfCatalog.loadFileInfo(entry.id, entry.sha, entry.fileName) }
                    if (update?.sizeBytes != null) results.send(update) else synchronized(this@HfPrefetcher) { failed += key }
                } finally {
                    synchronized(this@HfPrefetcher) { inFlight -= key }
                }
            }
        }
    }

    private companion object {
        const val BATCH_MS = 250L
    }
}
