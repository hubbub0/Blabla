package com.hubbub0.blabla

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** On-device speech models BlaBla can download. All free; Parakeet is CC-BY-4.0 from NVIDIA. */
enum class OfflineModel(
    val label: String, val approxMb: Int, val note: String,
    private val repo: String, val files: List<String>, val isWhisper: Boolean,
) {
    PARAKEET("Parakeet v2", 630, "Recommended. Fastest and most accurate offline model in testing",
        "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"), false),
    WHISPER_BASE("Whisper Base", 150, "Small download, fine for quick notes",
        "csukuangfj/sherpa-onnx-whisper-base.en", listOf("base.en-encoder.int8.onnx", "base.en-decoder.int8.onnx", "base.en-tokens.txt"), true),
    WHISPER_SMALL("Whisper Small", 360, "Middle ground",
        "csukuangfj/sherpa-onnx-whisper-small.en", listOf("small.en-encoder.int8.onnx", "small.en-decoder.int8.onnx", "small.en-tokens.txt"), true),
    WHISPER_TURBO("Whisper Turbo", 990, "Biggest; slow on most phones and needs lots of memory",
        "csukuangfj/sherpa-onnx-whisper-turbo", listOf("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"), true);

    fun url(file: String) = "https://huggingface.co/$repo/resolve/main/$file"
    fun dir(context: Context) = File(context.filesDir, "offline/$name")
    fun installed(context: Context) = files.all { File(dir(context), it).let { f -> f.exists() && f.length() > 0 } }
}

object Downloader {
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    /**
     * Downloads to "<name>.part" and renames when complete. If a download was cut off,
     * the next try picks up where it stopped instead of starting over.
     */
    fun fetch(url: String, out: File, onBytes: (Long) -> Unit) {
        if (out.exists() && out.length() > 0) { onBytes(out.length()); return }
        out.parentFile?.mkdirs()
        val part = File(out.path + ".part")
        val have = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download failed (${r.code}) for ${out.name}")
            val append = r.code == 206
            var done = if (append) have else 0L
            val body = r.body ?: throw IOException("Empty download for ${out.name}")
            body.byteStream().use { inp ->
                FileOutputStream(part, append).use { o ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val k = inp.read(buf); if (k < 0) break
                        o.write(buf, 0, k); done += k; onBytes(done)
                    }
                }
            }
        }
        if (!part.renameTo(out)) throw IOException("Couldn't save ${out.name}")
    }

    /** Blocking. progress gets 0..100. */
    fun model(context: Context, model: OfflineModel, progress: (Int) -> Unit) {
        val total = model.approxMb * 1024L * 1024L
        var before = 0L
        for (name in model.files) {
            val f = File(model.dir(context), name)
            var last = -1
            fetch(model.url(name), f) { b -> val p = ((before + b) * 100 / total).toInt().coerceAtMost(99); if (p != last) { last = p; progress(p) } }
            before += f.length()
        }
        progress(100)
    }

    fun delete(context: Context, model: OfflineModel) { model.dir(context).deleteRecursively(); OfflineTranscriber.forget(model) }
}

/** Transcription on the phone. Nothing leaves the device. */
class OfflineTranscriber(private val context: Context, private val model: OfflineModel) {
    val label = "${model.label} (offline)"

    fun transcribe(samples: FloatArray): String {
        if (!model.installed(context)) throw TranscriptionException("Offline model not downloaded. Get it in the app.", false)
        // One clip at a time: the on-device engine is shared and not safe to run twice at once.
        synchronized(DECODE_LOCK) { return run(samples) }
    }

    private fun run(samples: FloatArray): String {
        val rec = recognizer(context, model)
        // Cut at pauses into pieces under 25 seconds; Whisper can't take more than 30 at once.
        val pieces = Speech.chunks(Speech.segments(context, samples), maxSec = 25f)
        val texts = ArrayList<String>()
        for (p in pieces) {
            val s = rec.createStream()
            try { s.acceptWaveform(p, 16000); rec.decode(s); texts += rec.getResult(s).text.trim() } finally { s.release() }
        }
        return texts.filter { it.isNotEmpty() }.joinToString(" ")
    }

    companion object {
        private val DECODE_LOCK = Any()
        private var cached: Pair<OfflineModel, OfflineRecognizer>? = null

        @Synchronized
        fun recognizer(context: Context, model: OfflineModel): OfflineRecognizer {
            cached?.let { if (it.first == model) return it.second else it.second.release() }
            val d = model.dir(context)
            fun f(i: Int) = File(d, model.files[i]).path
            val mc = if (model.isWhisper) OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(encoder = f(0), decoder = f(1), language = "en", task = "transcribe"),
                tokens = f(2), numThreads = 4, modelType = "whisper",
            ) else OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(encoder = f(0), decoder = f(1), joiner = f(2)),
                tokens = f(3), numThreads = 4, modelType = "nemo_transducer",
            )
            val rec = OfflineRecognizer(null, OfflineRecognizerConfig(featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80), modelConfig = mc))
            cached = model to rec
            return rec
        }

        @Synchronized
        fun forget(model: OfflineModel) { cached?.let { if (it.first == model) { it.second.release(); cached = null } } }
    }
}

/**
 * Runs each clip through the voice filter (if on), then the chosen engine, then fixes
 * near misses of the custom word list. Cloud first falls back to the phone when there's no signal.
 */
class TranscriptionRouter(private val context: Context, private val prefs: Prefs) {
    data class Result(val text: String, val engine: String, val droppedSec: Float = 0f)

    fun transcribe(audio: File): Result {
        var file = audio
        var samples: FloatArray? = null
        var dropped = 0f
        var tmp: File? = null
        if (prefs.voiceFilter && VoiceFilter.ready(context)) {
            val all = WavWriter.readFloats(audio)
            val r = VoiceFilter.filter(context, all, prefs.voiceThreshold)
            dropped = r.droppedSec
            if (r.kept.isEmpty()) return Result("", "filtered", dropped)
            samples = r.kept
            if (dropped > 0f) {
                tmp = File(audio.parentFile, audio.nameWithoutExtension + "_mine.wav")
                WavWriter(tmp).apply { write(toShorts(r.kept), r.kept.size); close() }
                file = tmp
            }
        }
        try {
            val offline = prefs.offlineModel?.takeIf { it.installed(context) }?.let { OfflineTranscriber(context, it) }
            fun local(): String = (offline ?: throw TranscriptionException("No offline model downloaded.", false))
                .transcribe(samples ?: WavWriter.readFloats(file))
            val (text, engine) = when (prefs.engineMode) {
                Prefs.MODE_OFFLINE -> local() to "offline"
                Prefs.MODE_CLOUD -> prefs.transcriber().transcribe(file) to "cloud"
                else -> if (prefs.apiKey.isBlank()) local() to "offline" else try {
                    prefs.transcriber().transcribe(file) to "cloud"
                } catch (e: TranscriptionException) {
                    if (e.retriable && offline != null) local() to "offline" else throw e
                }
            }
            return Result(WordFixer.fix(text, prefs.keyterms), engine, dropped)
        } finally { tmp?.delete() }
    }

    private fun toShorts(f: FloatArray) = ShortArray(f.size) { (f[it] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort() }
}
