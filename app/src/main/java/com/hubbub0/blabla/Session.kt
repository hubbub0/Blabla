package com.hubbub0.blabla

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** One thing captured during a session: a spoken clip or a screenshot. */
data class Entry(
    val id: String = UUID.randomUUID().toString(),
    val type: String,               // TYPE_TEXT or TYPE_SHOT
    var text: String = "",
    var status: String = STATUS_DONE,
    var audioPath: String? = null,  // kept until the clip is transcribed, so failures can retry
    var imageUri: String? = null,
    var shotNo: Int = 0,
    var error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    var sent: Boolean = false,       // already sent to a route
    var engine: String? = null,      // "cloud" or "offline"
    var routeAfter: String? = null,  // route id to send to once earlier clips finish transcribing
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("type", type).put("text", text).put("status", status)
        .put("audioPath", audioPath ?: JSONObject.NULL)
        .put("imageUri", imageUri ?: JSONObject.NULL)
        .put("shotNo", shotNo).put("error", error ?: JSONObject.NULL)
        .put("createdAt", createdAt).put("sent", sent)
        .put("engine", engine ?: JSONObject.NULL).put("routeAfter", routeAfter ?: JSONObject.NULL)

    companion object {
        const val TYPE_TEXT = "text"
        const val TYPE_SHOT = "shot"
        const val STATUS_PENDING = "pending"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"

        fun fromJson(o: JSONObject) = Entry(
            id = o.getString("id"),
            type = o.getString("type"),
            text = o.optString("text"),
            status = o.optString("status", STATUS_DONE),
            audioPath = o.optStringOrNull("audioPath"),
            imageUri = o.optStringOrNull("imageUri"),
            shotNo = o.optInt("shotNo"),
            error = o.optStringOrNull("error"),
            createdAt = o.optLong("createdAt"),
            sent = o.optBoolean("sent"),
            engine = o.optStringOrNull("engine"),
            routeAfter = o.optStringOrNull("routeAfter"),
        )
    }
}

private fun JSONObject.optStringOrNull(k: String): String? =
    if (isNull(k) || !has(k)) null else getString(k)

/**
 * A review session: everything said and captured between "new session" taps.
 * Sessions are the unit that later integrations and the AI packaging pass will receive.
 */
data class Session(
    val id: String = UUID.randomUUID().toString(),
    val startedAt: Long = System.currentTimeMillis(),
    val entries: MutableList<Entry> = mutableListOf(),
) {
    val shotCount get() = entries.count { it.type == Entry.TYPE_SHOT }
    val failedCount get() = entries.count { it.status == Entry.STATUS_FAILED }
    val pendingCount get() = entries.count { it.status == Entry.STATUS_PENDING }
    val imageUris get() = entries.mapNotNull { if (it.type == Entry.TYPE_SHOT) it.imageUri else null }
    /** What a send would cover: everything not sent yet, or the whole session if all of it went already. */
    val toSend get() = entries.filter { !it.sent && it.status == Entry.STATUS_DONE }.ifEmpty { entries.filter { it.status == Entry.STATUS_DONE } }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("startedAt", startedAt)
        .put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): Session {
            val arr = o.optJSONArray("entries") ?: JSONArray()
            val list = MutableList(arr.length()) { Entry.fromJson(arr.getJSONObject(it)) }
            return Session(o.getString("id"), o.getLong("startedAt"), list)
        }
    }
}

/** Turns a session into plain text for copying, sharing or sending on. */
object SessionFormatter {
    fun title(s: Session, locale: Locale = Locale.US): String =
        "BlaBla, " + SimpleDateFormat("EEE MMM d, h:mm a", locale).format(Date(s.startedAt))

    fun body(s: Session): String = body(s.entries)

    fun body(entries: List<Entry>): String {
        val parts = mutableListOf<String>()
        for (e in entries) {
            when {
                e.type == Entry.TYPE_SHOT -> parts += "[Screenshot ${e.shotNo}]"
                e.status == Entry.STATUS_PENDING -> parts += "[transcribing...]"
                e.status == Entry.STATUS_FAILED -> parts += "[clip not transcribed yet]"
                e.text.isNotBlank() -> parts += e.text.trim()
            }
        }
        return parts.joinToString("\n\n")
    }

    fun full(s: Session, locale: Locale = Locale.US): String = full(s, s.entries, locale)

    fun full(s: Session, entries: List<Entry>, locale: Locale = Locale.US): String {
        val b = body(entries)
        return if (b.isEmpty()) title(s, locale) else title(s, locale) + "\n\n" + b
    }
}

/** Sessions saved as small JSON files in app storage. */
class SessionStore(private val dir: File) {
    init { dir.mkdirs() }

    private fun file(id: String) = File(dir, "$id.json")

    fun save(s: Session) {
        val tmp = File(dir, "${s.id}.tmp")
        tmp.writeText(s.toJson().toString())
        tmp.renameTo(file(s.id))
    }

    fun load(id: String): Session? = try {
        file(id).takeIf { it.exists() }?.let { Session.fromJson(JSONObject(it.readText())) }
    } catch (e: Exception) { null }

    fun list(): List<Session> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { f -> try { Session.fromJson(JSONObject(f.readText())) } catch (e: Exception) { null } }
        .sortedByDescending { it.startedAt }

    fun delete(id: String) { file(id).delete() }
}
