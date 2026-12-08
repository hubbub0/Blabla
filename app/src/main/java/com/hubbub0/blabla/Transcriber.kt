package com.hubbub0.blabla

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class TranscriptionException(message: String, val retriable: Boolean) : Exception(message)

/**
 * A speech-to-text engine. The cloud engine is the default; an on-device
 * Whisper engine slots in here later as the offline backup.
 */
interface Transcriber {
    val label: String
    /** Blocking. Call off the main thread. */
    fun transcribe(audio: File): String
}

/** ElevenLabs Scribe over the speech-to-text REST endpoint. */
class ScribeTranscriber(
    private val apiKey: String,
    private val modelId: String = MODEL_V3,
    private val keyterms: List<String> = emptyList(),
    private val languageCode: String? = "en",
    private val baseUrl: String = "https://api.elevenlabs.io",
    private val client: OkHttpClient = defaultClient,
) : Transcriber {

    override val label = "ElevenLabs $modelId"

    override fun transcribe(audio: File): String {
        if (apiKey.isBlank()) throw TranscriptionException("Add your ElevenLabs API key in the app.", false)
        var model = modelId
        var terms = keyterms
        repeat(3) {
            val r = call(audio, model, terms)
            when {
                r.code in 200..299 -> return parseText(r.body)
                // Keyterm format or limits rejected: transcribe without them rather than lose the clip.
                r.code == 422 && terms.isNotEmpty() -> terms = emptyList()
                // Newest model not on this account yet: fall back one model.
                r.code in setOf(400, 422) && model == MODEL_V3 && r.body.contains("model", true) -> model = MODEL_V2
                r.code == 401 || r.code == 403 ->
                    throw TranscriptionException("ElevenLabs refused the key (${r.code}). Check it in the app.", false)
                r.code == 429 || r.code >= 500 ->
                    throw TranscriptionException("ElevenLabs busy (${r.code}). Tap retry.", true)
                else -> throw TranscriptionException("ElevenLabs error ${r.code}: ${r.body.take(160)}", true)
            }
        }
        throw TranscriptionException("ElevenLabs kept rejecting the request.", true)
    }

    private data class Resp(val code: Int, val body: String)

    private fun call(audio: File, model: String, terms: List<String>): Resp {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model_id", model)
            .addFormDataPart("file", audio.name, audio.asRequestBody((if (audio.name.endsWith(".wav")) "audio/wav" else "audio/mp4").toMediaType()))
            .addFormDataPart("tag_audio_events", "false")
            .addFormDataPart("timestamps_granularity", "none")
        languageCode?.takeIf { it.isNotBlank() }?.let { form.addFormDataPart("language_code", it) }
        terms.forEach { form.addFormDataPart("keyterms", it) }
        val req = Request.Builder()
            .url("$baseUrl/v1/speech-to-text")
            .header("xi-api-key", apiKey)
            .post(form.build())
            .build()
        return try {
            client.newCall(req).execute().use { Resp(it.code, it.body?.string().orEmpty()) }
        } catch (e: IOException) {
            throw TranscriptionException("No connection. Clip saved, tap retry.", true)
        }
    }

    companion object {
        const val MODEL_V3 = "scribe_v3"
        const val MODEL_V2 = "scribe_v2"
        /** Over 100 keyterms ElevenLabs bills each clip as at least 20 seconds. */
        const val MAX_KEYTERMS = 100

        val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()

        fun parseText(body: String): String = try {
            JSONObject(body).optString("text").trim()
        } catch (e: Exception) {
            throw TranscriptionException("Unreadable reply from ElevenLabs.", true)
        }

        /** Keyterms ElevenLabs accepts: up to 50 chars, 5 words, none of < > { } [ ] \ */
        fun cleanKeyterms(raw: String): List<String> = raw.lines()
            .map { it.trim().replace(Regex("[<>{}\\[\\]\\\\]"), "") }
            .filter { it.isNotEmpty() && it.length <= 50 && it.split(Regex("\\s+")).size <= 5 }
            .distinct()
            .take(MAX_KEYTERMS)
    }
}
