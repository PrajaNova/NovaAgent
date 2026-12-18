package com.prajanova.agent.platform.attach

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Turns text into vectors whose closeness means similar meaning. One use: open, embed, close. */
interface Embedder : AutoCloseable {
    fun embed(text: String): FloatArray
}

/**
 * Finds the pieces of a long document closest to a question, with EmbeddingGemma 2. The model is loaded for one search
 * and closed, so it doesn't stay in memory next to the phone brain. Vectors of the latest document stay until [forget].
 */
class DocSearch(
    /** The downloaded model file, or null. */
    private val modelFile: suspend () -> File?,
    private val native: CoroutineDispatcher,
    private val open: (File) -> Embedder,
) {
    private class Indexed(val pieces: List<String>, val vectors: List<FloatArray>)

    @Volatile private var indexed: Indexed? = null

    fun forget() { indexed = null }

    /** Indexes into [pieces], best match first; null when the search model isn't downloaded. */
    suspend fun rank(question: String, pieces: List<String>): List<Int>? {
        val file = modelFile() ?: return null
        return withContext(native) {
            open(file).use { embedder ->
                val vectors = indexed?.takeIf { it.pieces == pieces }?.vectors ?: pieces.map {
                    ensureActive()
                    embedder.embed("title: none | text: ${it.trim()}")
                }.also { indexed = Indexed(pieces, it) }
                val asked = embedder.embed("task: search result | query: ${question.trim()}")
                vectors.indices.sortedByDescending { dot(asked, vectors[it]) }
            }
        }
    }

    // The vectors have length 1, so this is the cosine similarity.
    private fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }
}

/** EmbeddingGemma 2 on LiteRT-LM, on the CPU: the GPU holds the phone brain. */
class LiteRtEmbedder(file: File, cacheDir: File) : Embedder {
    private val engine = EmbeddingEngine(
        EmbeddingEngineConfig(modelPath = file.path, backend = Backend.CPU(), cacheDir = cacheDir.path, maxInputLength = MAX_TOKENS),
    )

    init {
        cacheDir.mkdirs()
        try {
            engine.initialize()
        } catch (t: Throwable) {
            runCatching { engine.close() }
            throw t
        }
    }

    override fun embed(text: String): FloatArray =
        engine.computeEmbedding(listOf(InputData.Text(text)), EmbeddingOptions(normalize = true)).embedding

    override fun close() = engine.close()

    private companion object {
        /** One of the model's input sizes; a 1,200-character piece is about 350 tokens, more in other scripts. */
        const val MAX_TOKENS = 1_024
    }
}
