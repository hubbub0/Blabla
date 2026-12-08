package com.hubbub0.blabla

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One microphone stream at 16 kHz for everything: listening for the code word,
 * recording clips (as WAV, which both Scribe and on-device Whisper read), and
 * spotting silence to end hands-free clips.
 */
class AudioEngine(private val clipsDir: File, private val listener: Listener) {

    interface Listener {
        fun onCodeWord()
        /** A hands-free clip ended by itself after silence, or never got speech (file null). */
        fun onAutoStopped(file: File?)
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    private val wakeLock = Any()
    private var wake: WakeWord? = null
    @Volatile private var wakeNeedsReset = false
    val hasWake get() = synchronized(wakeLock) { wake != null }

    /** Swaps the code word listener. The old one is released here, never while the mic thread is using it. */
    fun swapWake(next: WakeWord?) {
        synchronized(wakeLock) { val old = wake; wake = next; old?.release() }
    }
    @Volatile var listening = false
        private set

    private val lock = Any()
    private var clip: WavWriter? = null
    private var handsFree = false
    private var heardSpeech = false
    private var silentMs = 0
    private var clipMs = 0
    private var noiseFloor = 300.0
    @Volatile var silenceToStopMs = 2500
    @Volatile var startedAt = 0L
        private set

    val isRecording get() = synchronized(lock) { clip != null }

    /** Start or stop listening for the code word. The mic stays open only while listening or recording. */
    fun setListening(on: Boolean) { listening = on; ensureThread() }

    fun startClip(handsFree: Boolean): File {
        val f = File(clipsDir.apply { mkdirs() }, "clip_${System.currentTimeMillis()}.wav")
        synchronized(lock) {
            clip?.close()
            clip = WavWriter(f)
            this.handsFree = handsFree
            heardSpeech = false; silentMs = 0; clipMs = 0
            startedAt = System.currentTimeMillis()
        }
        ensureThread()
        return f
    }

    /** Ends the clip. Returns null if it was too short to keep. */
    fun stopClip(): File? {
        val w = synchronized(lock) { val c = clip; clip = null; c } ?: return null
        val ms = w.close()
        wakeNeedsReset = true
        ensureThread()
        return if (ms >= 400) w.file else { w.file.delete(); null }
    }

    fun cancelClip() { stopClip()?.delete() }

    fun shutdown() { listening = false; cancelClip(); running = false; thread?.join(500); thread = null; swapWake(null) }

    @Synchronized
    private fun ensureThread() {
        val need = listening || isRecording
        if (need && thread == null) {
            running = true
            thread = Thread(::loop, "blabla-audio").apply { start() }
        } else if (!need && thread != null) {
            running = false
            thread = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // The previous mic session can take a moment to let go, so try a few times before giving up.
        var rec: AudioRecord? = null
        for (attempt in 0 until 4) {
            val r = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(minBuf, FRAME * 4))
            } catch (e: Exception) { null }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
            r?.release()
            Thread.sleep(250)
        }
        if (rec == null) {
            thread = null
            main.post { listener.onError("Mic is busy in another app") }
            return
        }
        val buf = ShortArray(FRAME)
        val floats = FloatArray(FRAME)
        rec.startRecording()
        try {
            while (running && Thread.currentThread() === thread) {
                val n = rec.read(buf, 0, FRAME)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) { val v = buf[i]; sum += v * v.toDouble(); floats[i] = v / 32768f }
                val rms = sqrt(sum / n)
                val frameMs = n * 1000 / RATE
                var autoStop = false
                var gotSpeech = true
                synchronized(lock) {
                    val c = clip
                    if (c != null) {
                        c.write(buf, n)
                        clipMs += frameMs
                        if (handsFree) {
                            val speech = rms > max(noiseFloor * 3.0, 450.0)
                            if (speech) { heardSpeech = true; silentMs = 0 } else silentMs += frameMs
                            if (heardSpeech && silentMs >= silenceToStopMs) autoStop = true
                            if (!heardSpeech && clipMs >= NO_SPEECH_MS) { autoStop = true; gotSpeech = false }
                        }
                        if (clipMs >= MAX_CLIP_MS) autoStop = true
                    } else {
                        // Track the room's background level while idle.
                        noiseFloor = if (rms < noiseFloor) noiseFloor * 0.9 + rms * 0.1 else noiseFloor * 0.995 + rms * 0.005
                    }
                }
                if (autoStop) {
                    val f = stopClip()
                    if (!gotSpeech) { f?.delete(); main.post { listener.onAutoStopped(null) } }
                    else main.post { listener.onAutoStopped(f) }
                    continue
                }
                if (!isRecording && listening) {
                    val heard = synchronized(wakeLock) {
                        val w = wake ?: return@synchronized false
                        if (wakeNeedsReset) { wakeNeedsReset = false; w.reset() }
                        try { w.accept(if (n == FRAME) floats else floats.copyOf(n)) } catch (e: Exception) { false }
                    }
                    if (heard) main.post { listener.onCodeWord() }
                }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
    }

    companion object {
        const val RATE = 16000
        private const val FRAME = 1600            // 100 ms
        private const val NO_SPEECH_MS = 7000
        const val MAX_CLIP_MS = 15 * 60 * 1000
    }
}

/** Minimal 16-bit mono WAV writer that fixes up its header on close. */
class WavWriter(val file: File) {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(ByteArray(44)) }
    private var bytes = 0L
    private val tmp = ByteArray(3200)

    fun write(samples: ShortArray, n: Int) {
        var i = 0
        while (i < n) {
            val m = minOf(n - i, tmp.size / 2)
            for (k in 0 until m) { val v = samples[i + k].toInt(); tmp[2 * k] = v.toByte(); tmp[2 * k + 1] = (v shr 8).toByte() }
            raf.write(tmp, 0, m * 2); bytes += m * 2; i += m
        }
    }

    /** Returns the clip length in milliseconds. */
    fun close(): Long {
        raf.seek(0); raf.write(header(bytes)); raf.close()
        return bytes * 1000 / (AudioEngine.RATE * 2)
    }

    companion object {
        fun header(dataBytes: Long): ByteArray {
            val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()); b.putInt((36 + dataBytes).toInt()); b.put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(1)
            b.putInt(AudioEngine.RATE); b.putInt(AudioEngine.RATE * 2); b.putShort(2); b.putShort(16)
            b.put("data".toByteArray()); b.putInt(dataBytes.toInt())
            return b.array()
        }

        /** Reads a file written by WavWriter back as floats for Whisper. */
        fun readFloats(file: File): FloatArray {
            val all = file.readBytes()
            val n = (all.size - 44) / 2
            return FloatArray(maxOf(n, 0)) { i ->
                val lo = all[44 + 2 * i].toInt() and 0xff; val hi = all[45 + 2 * i].toInt()
                ((hi shl 8) or lo).toShort() / 32768f
            }
        }
    }
}
