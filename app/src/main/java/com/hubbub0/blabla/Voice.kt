package com.hubbub0.blabla

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.sqrt

/** A stretch of speech inside a clip. start is a sample index at 16 kHz. */
class Segment(val start: Int, val samples: FloatArray) {
    val seconds get() = samples.size / 16000f
}

/** Finds where someone is talking, with the Silero voice detector that ships inside the app. */
object Speech {
    private var vad: Vad? = null

    @Synchronized
    fun segments(context: Context, samples: FloatArray): List<Segment> {
        val v = vad ?: Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = asset(context, "silero_vad.onnx").path,
                minSilenceDuration = 0.4f, minSpeechDuration = 0.25f, maxSpeechDuration = 8f,
            ),
            sampleRate = 16000,
        )).also { vad = it }
        v.reset()
        val out = ArrayList<Segment>()
        var i = 0
        while (i < samples.size) {
            val end = minOf(samples.size, i + 512)
            v.acceptWaveform(samples.copyOfRange(i, end))
            while (!v.empty()) { val s = v.front(); out += Segment(s.start.toInt(), s.samples); v.pop() }
            i = end
        }
        v.flush()
        while (!v.empty()) { val s = v.front(); out += Segment(s.start.toInt(), s.samples); v.pop() }
        return out
    }

    /**
     * Groups speech into pieces of at most maxSec, cut at pauses, so the offline
     * engines never split a word down the middle. Short gaps get a little padding back.
     */
    fun chunks(segments: List<Segment>, maxSec: Float = 25f): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        var cur = ArrayList<FloatArray>()
        var len = 0
        val pad = FloatArray(3200) // 0.2 s of quiet between pieces helps the models
        for (s in segments) {
            if (len > 0 && (len + s.samples.size) / 16000f > maxSec) { out += join(cur); cur = ArrayList(); len = 0 }
            if (len > 0) { cur += pad; len += pad.size }
            cur += s.samples; len += s.samples.size
        }
        if (len > 0) out += join(cur)
        return out
    }

    fun join(parts: List<FloatArray>): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }

    /** Copies a bundled model file to app storage once so it can load by path. */
    fun asset(context: Context, name: String): File {
        val f = File(context.filesDir, name)
        if (!f.exists() || f.length() == 0L) context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }
}

/**
 * Keeps only the owner's voice. The owner records about half a minute once; after that,
 * every clip is split into stretches of speech and anything that doesn't sound like them
 * is dropped on the phone, before transcription or sending.
 */
object VoiceFilter {
    const val MODEL_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
    const val MODEL_MB = 28
    private var extractor: SpeakerEmbeddingExtractor? = null

    fun modelFile(context: Context) = File(context.filesDir, "voice/speaker.onnx")
    private fun profileFile(context: Context) = File(context.filesDir, "voice/profile.bin")
    fun hasModel(context: Context) = modelFile(context).let { it.exists() && it.length() > 1_000_000 }
    fun hasProfile(context: Context) = profileFile(context).exists()
    fun ready(context: Context) = hasModel(context) && hasProfile(context)

    @Synchronized
    private fun ext(context: Context): SpeakerEmbeddingExtractor =
        extractor ?: SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(model = modelFile(context).path, numThreads = 2)).also { extractor = it }

    @Synchronized
    fun embed(context: Context, samples: FloatArray): FloatArray {
        val e = ext(context)
        val s = e.createStream()
        try {
            s.acceptWaveform(samples, 16000); s.inputFinished()
            return normalize(e.compute(s))
        } finally { s.release() }
    }

    /** Builds the voice profile from an enrollment recording. Needs at least 8 seconds of speech. */
    fun enroll(context: Context, samples: FloatArray): Float {
        val segs = Speech.segments(context, samples).filter { it.seconds >= 0.8f }
        val speech = segs.sumOf { it.seconds.toDouble() }.toFloat()
        if (speech < 8f) throw IllegalStateException("Only heard ${"%.0f".format(speech)} seconds of speech. Read the whole paragraph.")
        val embs = segs.map { embed(context, it.samples) }
        val avg = FloatArray(embs[0].size)
        for (e in embs) for (i in avg.indices) avg[i] += e[i]
        save(context, normalize(avg))
        return speech
    }

    fun forget(context: Context) { profileFile(context).delete() }

    data class Result(val kept: FloatArray, val keptSec: Float, val droppedSec: Float)

    /** threshold: how close a stretch of speech must sound to the owner, 0..1. */
    fun filter(context: Context, samples: FloatArray, threshold: Float): Result {
        val profile = load(context) ?: return Result(samples, samples.size / 16000f, 0f)
        val segs = Speech.segments(context, samples)
        val scores = segs.map { cosine(embed(context, it.samples), profile) }
        val keep = decide(segs.map { it.seconds }, scores, threshold)
        val kept = segs.filterIndexed { i, _ -> keep[i] }
        val keptSec = kept.sumOf { it.seconds.toDouble() }.toFloat()
        val droppedSec = segs.filterIndexed { i, _ -> !keep[i] }.sumOf { it.seconds.toDouble() }.toFloat()
        return Result(Speech.join(kept.map { it.samples }), keptSec, droppedSec)
    }

    /**
     * Which stretches to keep. Short bits ("okay", "yeah") carry little voice
     * information, so they pass with a lower score when they follow the owner talking.
     */
    fun decide(durations: List<Float>, scores: List<Float>, threshold: Float): BooleanArray {
        val keep = BooleanArray(scores.size)
        for (i in scores.indices) {
            keep[i] = scores[i] >= threshold ||
                (durations[i] < 1.0f && i > 0 && keep[i - 1] && scores[i] >= threshold - 0.2f)
        }
        return keep
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        var d = 0f
        for (i in a.indices) d += a[i] * b[i]
        return d // both already unit length
    }

    fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x.toDouble()
        val s = sqrt(n).toFloat().takeIf { it > 0 } ?: 1f
        return FloatArray(v.size) { v[it] / s }
    }

    private fun save(context: Context, v: FloatArray) {
        val f = profileFile(context).apply { parentFile?.mkdirs() }
        DataOutputStream(f.outputStream()).use { o -> o.writeInt(v.size); v.forEach { o.writeFloat(it) } }
    }

    private fun load(context: Context): FloatArray? = try {
        DataInputStream(profileFile(context).inputStream()).use { i -> FloatArray(i.readInt()) { i.readFloat() } }
    } catch (e: Exception) { null }
}

/**
 * Fixes near misses of the custom word list in a transcript, mostly for the offline
 * engines, which can't take a word list: "Habob" becomes "Hubbub", "Palspo" becomes "Poulsbo".
 */
object WordFixer {
    fun fix(text: String, terms: List<String>): String {
        if (terms.isEmpty() || text.isBlank()) return text
        val tokens = Regex("\\S+").findAll(text).toList()
        val words = tokens.map { core(it.value) }
        val out = tokens.map { it.value }.toMutableList()
        val used = BooleanArray(tokens.size)
        for (term in terms.sortedByDescending { it.split(' ').size }) {
            val n = term.trim().split(Regex("\\s+")).size
            if (n == 0) continue
            var i = 0
            while (i + n <= tokens.size) {
                if ((i until i + n).any { used[it] }) { i++; continue }
                val heardWords = words.subList(i, i + n)
                val heard = heardWords.joinToString(" ")
                // Everyday words ("several groups") are left alone even when they sound close.
                val allCommon = heardWords.all { it.lowercase() in COMMON }
                if (heard.isNotEmpty() && !allCommon && close(heard, term)) {
                    val lead = leading(tokens[i].value); val trail = trailing(tokens[i + n - 1].value)
                    out[i] = lead + term + trail
                    for (k in i + 1 until i + n) out[k] = ""
                    for (k in i until i + n) used[k] = true
                    i += n
                } else i++
            }
        }
        return out.filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** Close enough to be the same word misheard, but not a different everyday word. */
    fun close(heard: String, term: String): Boolean {
        val a = heard.lowercase().replace(Regex("[^a-z]"), ""); val b = term.lowercase().replace(Regex("[^a-z]"), "")
        if (a.length < 4 || b.length < 4) return false
        if (a == b) return true
        val plain = VoiceCommands.similarity(a, b)
        val sound = soundRatio(a, b)
        val sameStart = a[0] == b[0] || (a[0] in VOWELS && b[0] in VOWELS)
        return sameStart && ((sound >= 0.8 && plain >= 0.5) || (sound == 1.0 && a.length >= 4))
    }

    private val VOWELS = "aeiouy"
    private val COMMON = setOf("a", "able", "about", "above", "add", "after", "all", "allow", "also", "an", "and", "any", "appear", "are", "as", "ask", "at", "back", "bad", "be", "because", "been", "believe", "big", "bring", "bubble", "build", "but", "buy", "by", "call", "can", "case", "change", "come", "company", "consider", "continue", "could", "create", "cut", "day", "decide", "did", "die", "different", "do", "early", "even", "expect", "fact", "fall", "feel", "first", "follow", "for", "from", "get", "give", "go", "going", "good", "got", "great", "group", "groups", "grow", "had", "happen", "has", "have", "he", "hear", "help", "her", "high", "him", "his", "hobby", "hold", "how", "hubby", "if", "important", "in", "include", "into", "is", "it", "its", "just", "keep", "kill", "know", "large", "last", "lead", "learn", "left", "let", "like", "little", "live", "logo", "long", "look", "lose", "lot", "love", "made", "make", "many", "me", "meet", "more", "most", "move", "much", "my", "need", "new", "next", "no", "not", "now", "number", "of", "offer", "okay", "old", "on", "one", "only", "open", "or", "other", "our", "out", "over", "own", "page", "part", "parts", "pass", "pay", "people", "place", "play", "point", "price", "prices", "pricing", "provide", "public", "pull", "put", "raise", "reach", "read", "really", "remain", "remember", "report", "require", "right", "run", "said", "same", "say", "says", "see", "seem", "sell", "send", "serve", "set", "several", "she", "show", "sit", "slide", "small", "so", "some", "speak", "spend", "stand", "start", "stay", "still", "stop", "suggest", "sure", "table", "take", "talk", "than", "that", "the", "their", "them", "then", "there", "these", "they", "thing", "things", "think", "this", "time", "to", "try", "turn", "two", "understand", "up", "us", "use", "very", "wait", "walk", "want", "was", "watch", "way", "we", "week", "well", "were", "what", "when", "which", "who", "will", "win", "with", "work", "would", "write", "yeah", "year", "you", "young", "your")
    private fun soundRatio(a: String, b: String): Double {
        val sa = VoiceCommands.skeleton(a); val sb = VoiceCommands.skeleton(b)
        val d = Array(sa.length + 1) { IntArray(sb.length + 1) }
        for (i in 0..sa.length) d[i][0] = i
        for (j in 0..sb.length) d[0][j] = j
        for (i in 1..sa.length) for (j in 1..sb.length) d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (sa[i - 1] == sb[j - 1]) 0 else 1)
        return 1.0 - d[sa.length][sb.length].toDouble() / maxOf(sa.length, sb.length)
    }

    private fun core(w: String) = w.trim { !it.isLetterOrDigit() && it != '\'' }
    private fun leading(w: String) = w.takeWhile { !it.isLetterOrDigit() }
    private fun trailing(w: String) = w.takeLastWhile { !it.isLetterOrDigit() }
}
