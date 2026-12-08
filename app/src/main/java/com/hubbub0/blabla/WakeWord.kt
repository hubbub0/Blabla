package com.hubbub0.blabla

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Splits a phrase into the word pieces the keyword model understands, the same
 * way SentencePiece's unigram model does: the split with the best total score.
 */
class PieceTokenizer(lines: List<String>) {
    private val scores = HashMap<String, Double>()
    private val maxLen: Int

    init {
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size >= 3 && parts[2] == "1") scores[parts[0]] = parts[1].toDouble()
        }
        maxLen = scores.keys.maxOfOrNull { it.length } ?: 1
    }

    /** Letters, spaces and apostrophes only, upper case, single spaces. */
    fun normalize(phrase: String) = phrase.uppercase()
        .replace(Regex("[^A-Z' ]"), " ").replace("'", "")
        .trim().replace(Regex("\\s+"), " ")

    /** Pieces for the phrase, or null if some part cannot be spelled with the model's pieces. */
    fun encode(phrase: String): List<String>? {
        val norm = normalize(phrase)
        if (norm.isEmpty()) return null
        val s = "▁" + norm.replace(" ", "▁")
        val n = s.length
        val best = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val from = IntArray(n + 1) { -1 }
        best[0] = 0.0
        for (end in 1..n) {
            for (start in maxOf(0, end - maxLen) until end) {
                if (best[start] == Double.NEGATIVE_INFINITY) continue
                val sc = scores[s.substring(start, end)] ?: continue
                if (best[start] + sc > best[end]) { best[end] = best[start] + sc; from[end] = start }
            }
        }
        if (from[n] < 0) return null
        val out = ArrayList<String>()
        var i = n
        while (i > 0) { val j = from[i]; out.add(s.substring(j, i)); i = j }
        return out.reversed()
    }

    /** One keyword line for the spotter, e.g. "▁HE Y ▁STA CK Y @HEY_STACKY". */
    fun keywordLine(phrase: String): String? {
        val pieces = encode(phrase) ?: return null
        return pieces.joinToString(" ") + " @" + normalize(phrase).replace(' ', '_')
    }
}

/**
 * Always-on code word listener. Runs entirely on the phone with a 3.3M
 * parameter model, so listening costs battery but no money and sends nothing anywhere.
 */
class WakeWord(context: Context, phrase: String, sensitivity: Int) {
    private val spotter: KeywordSpotter
    private var stream: OnlineStream
    val label: String

    init {
        val dir = installModel(context)
        val tok = PieceTokenizer(File(dir, "vocab.tsv").readLines())
        val line = tok.keywordLine(phrase) ?: throw IllegalArgumentException("Can't use \"$phrase\" as a code word. Use plain words.")
        label = tok.normalize(phrase)
        val kwFile = File(dir, "keywords.txt").apply { writeText(line + "\n") }
        val threshold = when (sensitivity) { 0 -> 0.32f; 2 -> 0.18f; else -> 0.25f }
        val boost = when (sensitivity) { 0 -> 1.2f; 2 -> 2.2f; else -> 1.6f }
        spotter = KeywordSpotter(null, KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.onnx").path,
                    decoder = File(dir, "decoder.onnx").path,
                    joiner = File(dir, "joiner.onnx").path,
                ),
                tokens = File(dir, "tokens.txt").path,
                modelType = "zipformer2",
                numThreads = 1,
            ),
            keywordsFile = kwFile.path,
            keywordsScore = boost,
            keywordsThreshold = threshold,
        ))
        stream = spotter.createStream()
    }

    /** Feed 16 kHz mono samples; returns true when the code word was heard. */
    fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples, 16000)
        var heard = false
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            if (spotter.getResult(stream).keyword.isNotEmpty()) { heard = true; spotter.reset(stream) }
        }
        return heard
    }

    /** Clear anything half heard, e.g. after a recording. */
    fun reset() { stream.release(); stream = spotter.createStream() }

    fun release() { stream.release(); spotter.release() }

    companion object {
        private val FILES = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "vocab.tsv")

        /** Copies the bundled keyword model to app storage once, so it can load by file path. */
        fun installModel(context: Context): File {
            val dir = File(context.filesDir, "kws").apply { mkdirs() }
            for (name in FILES) {
                val f = File(dir, name)
                if (!f.exists() || f.length() == 0L) {
                    context.assets.open("kws/$name").use { inp -> f.outputStream().use { inp.copyTo(it) } }
                }
            }
            return dir
        }

        fun canUse(context: Context, phrase: String): Boolean =
            PieceTokenizer(context.assets.open("kws/vocab.tsv").bufferedReader().readLines()).encode(phrase) != null
    }
}
