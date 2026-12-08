package com.hubbub0.blabla

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * A named place notes can go. Say "send to <name>" at the end of a clip, or pick it in the notes panel.
 * Types: claude (opens the Claude app with the note ready), hubbub (files it as a note on a project),
 * webhook (POSTs JSON to any URL, e.g. a Zapier catch hook), copy.
 */
data class Route(
    val id: String = UUID.randomUUID().toString(),
    var name: String,
    var type: String,
    var project: String = "",
    var url: String = "",
    var aliases: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("type", type)
        .put("project", project).put("url", url).put("aliases", JSONArray(aliases))

    val summary get() = when (type) {
        TYPE_HUBBUB -> "Hubbub note on ${project.ifBlank { "?" }}"
        TYPE_WEBHOOK -> "Webhook ${url.substringAfter("://").substringBefore("/").ifBlank { "(no URL yet)" }}"
        TYPE_CLAUDE -> "Opens the Claude app with the note"
        else -> "Copies the note"
    }

    companion object {
        const val TYPE_CLAUDE = "claude"
        const val TYPE_HUBBUB = "hubbub"
        const val TYPE_WEBHOOK = "webhook"
        const val TYPE_COPY = "copy"

        fun fromJson(o: JSONObject) = Route(
            o.getString("id"), o.getString("name"), o.getString("type"),
            o.optString("project"), o.optString("url"),
            o.optJSONArray("aliases")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
        )

        fun defaults() = listOf(
            Route(name = "Claude", type = TYPE_CLAUDE),
            Route(name = "Hubbub", type = TYPE_HUBBUB, project = "sticky"),
            Route(name = "Clipboard", type = TYPE_COPY, aliases = listOf("copy")),
        )
    }
}

/** Finds "send to <route>" at the end of what was said, tolerating transcription misspellings. */
object VoiceCommands {
    data class Command(val routeQuery: String, val remaining: String)

    private val SEND = Regex(
        "(?i)(?:^|\\s+|(?<=[,.!?;:]))(?:(?:hey|hi|ok|okay|yo)[\\s,]+[\\p{L}' ]{2,24}?[\\s,.!]+)?" +
            "(?:please[\\s,]+)?send\\s+(?:this|it|that|these|everything|all|the\\s+notes?)?\\s*(?:over\\s+|off\\s+)?to\\s+" +
            "(?:the\\s+|my\\s+)?([\\p{L}0-9' -]{2,40}?)[\\s.!?,]*$")

    fun parse(text: String): Command? {
        val m = SEND.find(text.trim()) ?: return null
        val query = m.groupValues[1].trim()
        if (query.isEmpty()) return null
        return Command(query, text.trim().substring(0, m.range.first).trim().trimEnd(',', ';', ':'))
    }

    /** Strips a code word the transcriber caught at the very start of a hands-free clip. */
    fun stripLeadingCodeWord(text: String, codeWord: String): String {
        val words = codeWord.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return text
        val pattern = Regex("(?i)^\\s*" + words.joinToString("[\\s,.!]+") { fuzzyWord(it) } + "[\\s,.!]*")
        return text.replaceFirst(pattern, "").replaceFirstChar { it.uppercase() }
    }

    private fun fuzzyWord(w: String) = Regex.escape(w.take(3)) + "\\p{L}*"

    fun match(query: String, routes: List<Route>): Route? {
        var best: Route? = null
        var bestScore = 0.0
        for (r in routes) {
            for (name in listOf(r.name) + r.aliases) {
                val s = similarity(query, name)
                if (s > bestScore) { bestScore = s; best = r }
            }
        }
        return if (bestScore >= 0.72) best else null
    }

    fun similarity(a: String, b: String): Double {
        val na = norm(a); val nb = norm(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val plain = ratio(na, nb)
        val sound = ratio(skeleton(na), skeleton(nb))
        return maxOf(plain, sound * 0.95)
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** Rough sound-alike form: doubled letters collapsed, vowels merged. "Hubbub" and "Habob" both become "hab ab". */
    fun skeleton(s: String): String {
        val collapsed = s.replace(Regex("(.)\\1+"), "$1")
        return collapsed.replace(Regex("[aeiouy][aeiouywh]*"), "a").replace(Regex("(.)\\1+"), "$1")
    }

    private fun ratio(a: String, b: String): Double {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        return 1.0 - d[a.length][b.length].toDouble() / maxOf(a.length, b.length)
    }
}

/** Talks to Hubbub's MCP endpoint directly, the same tools Claude uses, with a Hubbub key. */
class HubbubClient(private val base: String, private val key: String, private val client: OkHttpClient = http) {
    private var nextId = 1

    fun call(tool: String, args: JSONObject): JSONObject {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", nextId++).put("method", "tools/call")
            .put("params", JSONObject().put("name", tool).put("arguments", args))
        val req = Request.Builder().url(base.trimEnd('/') + "/mcp")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val (code, text) = try { client.newCall(req).execute().use { it.code to (it.body?.string() ?: "") } }
            catch (e: IOException) { throw IOException("Couldn't reach Hubbub") }
        if (code == 401) throw IOException("Hubbub refused the key. Make a worker key in Hubbub People.")
        if (code !in 200..299) throw IOException("Hubbub error $code")
        val json = JSONObject(if (text.trimStart().startsWith("{")) text else text.lines().first { it.startsWith("data:") }.removePrefix("data:"))
        json.optJSONObject("error")?.let { throw IOException("Hubbub: " + it.optString("message")) }
        val result = json.getJSONObject("result")
        val inner = result.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
        val parsed = try { JSONObject(inner) } catch (e: Exception) { JSONObject().put("text", inner) }
        if (result.optBoolean("isError")) throw IOException("Hubbub: " + parsed.optString("error", inner))
        return parsed
    }

    /** Files screenshots in the project's Library, then adds the note as feedback pointing at them. */
    fun sendNote(project: String, title: String, text: String, images: List<ByteArray>): String {
        val links = ArrayList<String>()
        var firstId: String? = null
        images.forEachIndexed { i, jpg ->
            val media = call("media_add", JSONObject()
                .put("project", project).put("dept", "playtest").put("by", "BlaBla")
                .put("title", "BlaBla screenshot ${i + 1}, $title")
                .put("file_name", "BlaBla_${System.currentTimeMillis()}_${i + 1}.jpg")
                .put("content_type", "image/jpeg").put("tags", JSONArray(listOf("blabla")))
                .put("data_base64", java.util.Base64.getEncoder().encodeToString(jpg))).optJSONObject("media")
            media?.optString("file")?.takeIf { it.isNotBlank() }?.let { links += "Screenshot ${i + 1}: $it" }
            if (firstId == null) firstId = media?.optString("id")
        }
        val full = if (links.isEmpty()) text else text + "\n\n" + links.joinToString("\n")
        val args = JSONObject().put("project", project).put("by", "BlaBla").put("text", full)
            .put("kind", "other").put("about", title)
        firstId?.takeIf { it.isNotBlank() }?.let { args.put("media", it) }
        val fb = call("feedback_add", args).optJSONObject("feedback")
        return fb?.optString("id") ?: "sent"
    }

    companion object {
        val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
        const val DEFAULT_BASE = "https://universe-canon.netlify.app"

        /** Accepts a bare key or a whole connector link (…/k/<key>/mcp). Returns base and key. */
        fun parseKey(raw: String): Pair<String, String> {
            val t = raw.trim().removePrefix("Bearer ").trim()
            val m = Regex("^(https?://[^/]+)/k/([^/?#\\s]+)/mcp").find(t)
            return if (m != null) m.groupValues[1] to java.net.URLDecoder.decode(m.groupValues[2], "UTF-8") else DEFAULT_BASE to t
        }
    }
}

/** Sends entries of a session to a route. Blocking for network routes, so call off the main thread. */
object Sender {
    const val CLAUDE_PACKAGE = "com.anthropic.claude"

    fun send(context: Context, prefs: Prefs, route: Route, session: Session, entries: List<Entry>): String {
        val text = SessionFormatter.full(session, entries)
        val title = SessionFormatter.title(session)
        val shots = entries.mapNotNull { if (it.type == Entry.TYPE_SHOT) it.imageUri else null }
        return when (route.type) {
            Route.TYPE_COPY -> {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("BlaBla", text))
                "Copied"
            }
            Route.TYPE_CLAUDE -> { openClaude(context, title, text, shots); "Opened Claude" }
            Route.TYPE_WEBHOOK -> {
                if (route.url.isBlank()) throw IOException("${route.name} has no webhook URL yet")
                val payload = JSONObject().put("app", "BlaBla").put("route", route.name).put("title", title)
                    .put("text", text).put("screenshots", shots.size)
                    .put("notes", JSONArray(entries.filter { it.type == Entry.TYPE_TEXT && it.status == Entry.STATUS_DONE }.map { it.text }))
                val req = Request.Builder().url(route.url).post(payload.toString().toRequestBody("application/json".toMediaType())).build()
                HubbubClient.http.newCall(req).execute().use { if (!it.isSuccessful) throw IOException("${route.name} answered ${it.code}") }
                "Sent to ${route.name}"
            }
            Route.TYPE_HUBBUB -> {
                val (base, key) = HubbubClient.parseKey(prefs.hubbubKey)
                if (key.isBlank()) throw IOException("Add your Hubbub key in the app")
                val images = shots.mapNotNull { jpeg(context, it) }
                HubbubClient(base, key).sendNote(route.project.ifBlank { "sticky" }, title, text, images)
                "Sent to ${route.name}"
            }
            else -> throw IOException("Unknown route type ${route.type}")
        }
    }

    private fun openClaude(context: Context, title: String, text: String, shots: List<String>) {
        val uris = shots.map { Uri.parse(it) }
        val i = if (uris.isEmpty()) Intent(Intent.ACTION_SEND).setType("text/plain")
        else Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .apply {
                clipData = ClipData.newRawUri("shots", uris.first()).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it)) } }
            }
        i.putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, title)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val direct = Intent(i).setPackage(CLAUDE_PACKAGE)
        if (direct.resolveActivity(context.packageManager) != null) context.startActivity(direct)
        else context.startActivity(Intent.createChooser(i, "Send to Claude").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Screenshot as a JPEG under Hubbub's 4 MB inline limit. */
    private fun jpeg(context: Context, uri: String): ByteArray? = try {
        val bmp = context.contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it) } ?: return null
        val scaled = if (bmp.width > 1440) Bitmap.createScaledBitmap(bmp, 1440, bmp.height * 1440 / bmp.width, true) else bmp
        var q = 85
        var out: ByteArray
        do {
            out = ByteArrayOutputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, q, it); it.toByteArray() }
            q -= 15
        } while (out.size > 3_500_000 && q > 30)
        out
    } catch (e: Exception) { null }
}
