package com.hubbub0.blabla

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.TypedValue
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings kept on the phone. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("blabla", Context.MODE_PRIVATE)

    private fun str(k: String, d: String) = sp.getString(k, d) ?: d
    private fun put(k: String, v: String) = sp.edit().putString(k, v).apply()

    var apiKey: String get() = str("apiKey", ""); set(v) = put("apiKey", v.trim())
    var modelId: String get() = str("modelId", ScribeTranscriber.MODEL_V3); set(v) = put("modelId", v)
    var keytermsRaw: String get() = str("keyterms", DEFAULT_KEYTERMS); set(v) = put("keyterms", v)
    var currentSessionId: String? get() = sp.getString("session", null); set(v) = sp.edit().putString("session", v).apply()
    var dockX: Int get() = sp.getInt("dockX", -1); set(v) = sp.edit().putInt("dockX", v).apply()
    var dockY: Int get() = sp.getInt("dockY", -1); set(v) = sp.edit().putInt("dockY", v).apply()

    // Code word
    var codeWord: String get() = str("codeWord", "Hey Blah Blah"); set(v) = put("codeWord", v.trim())
    var wakeEnabled: Boolean get() = sp.getBoolean("wake", false); set(v) = sp.edit().putBoolean("wake", v).apply()
    /** 0 = fewer false starts, 1 = normal, 2 = hears it more easily. */
    var sensitivity: Int get() = sp.getInt("sens", 1); set(v) = sp.edit().putInt("sens", v).apply()
    var silenceSec: Int get() = sp.getInt("silence", 3); set(v) = sp.edit().putInt("silence", v).apply()

    // Engines
    var engineMode: String get() = str("engine", MODE_CLOUD_FIRST); set(v) = put("engine", v)
    var offlineModel: OfflineModel?
        get() = sp.getString("offlineModel", null)?.let { n -> OfflineModel.entries.firstOrNull { it.name == n } }
        set(v) = sp.edit().putString("offlineModel", v?.name).apply()

    // Voice filter
    var voiceFilter: Boolean get() = sp.getBoolean("voiceFilter", false); set(v) = sp.edit().putBoolean("voiceFilter", v).apply()
    /** 0 = loose, 1 = normal, 2 = strict. */
    var voiceStrictness: Int get() = sp.getInt("voiceStrict", 1); set(v) = sp.edit().putInt("voiceStrict", v).apply()
    val voiceThreshold get() = when (voiceStrictness) { 0 -> 0.4f; 2 -> 0.6f; else -> 0.5f }

    // Integrations
    var hubbubKey: String get() = str("hubbubKey", ""); set(v) = put("hubbubKey", v.trim())
    var routes: List<Route>
        get() = sp.getString("routes", null)?.let { s ->
            try { JSONArray(s).let { a -> List(a.length()) { Route.fromJson(a.getJSONObject(it)) } } } catch (e: Exception) { null }
        } ?: Route.defaults()
        set(v) = put("routes", JSONArray().apply { v.forEach { put(it.toJson()) } }.toString())

    val keyterms get() = ScribeTranscriber.cleanKeyterms(keytermsRaw)

    fun transcriber(): Transcriber = ScribeTranscriber(apiKey, modelId, keyterms)

    companion object {
        const val MODE_CLOUD_FIRST = "cloud_first"
        const val MODE_CLOUD = "cloud"
        const val MODE_OFFLINE = "offline"

        val DEFAULT_KEYTERMS = listOf(
            "Serval", "Serval Group", "Shoomadoggie", "Wonderland Cleaning", "Carpet Recovery",
            "Serval Plumbing", "Let's Work Together", "NoStack", "Hubbub", "BlaBla", "Kitsap", "Bainbridge", "Poulsbo",
        ).joinToString("\n")
    }
}

object Media {
    /** Saves a screenshot to Pictures/BlaBla and returns its content uri. */
    fun saveScreenshot(context: Context, bmp: Bitmap): Uri? {
        val name = "BlaBla_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/BlaBla")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = context.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            cr.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            cr.delete(uri, null, null); null
        }
    }

    fun delete(context: Context, uri: String?) {
        if (uri == null) return
        try { context.contentResolver.delete(Uri.parse(uri), null, null) } catch (_: Exception) {}
    }
}

/** Plain share sheet, for anything that is not a saved route. */
object ShareSheet {
    fun copy(context: Context, session: Session) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("BlaBla", SessionFormatter.full(session)))
    }

    fun share(context: Context, session: Session) {
        val text = SessionFormatter.full(session)
        val uris = session.imageUris.map { Uri.parse(it) }
        val send = if (uris.isEmpty()) Intent(Intent.ACTION_SEND).setType("text/plain")
        else Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("shots", uris.first()).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it)) } } }
        send.putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, SessionFormatter.title(session))
        context.startActivity(Intent.createChooser(send, "Send notes")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}

/** Hook for the later AI pass that cleans up and packages a session. Passes it through for now. */
fun interface SessionProcessor { fun process(session: Session): Session }
val PassThrough = SessionProcessor { it }

fun Context.dp(v: Number): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun rounded(color: Int, radiusPx: Float, strokeColor: Int? = null, strokePx: Int = 0) =
    GradientDrawable().apply {
        setColor(color); cornerRadius = radiusPx
        if (strokeColor != null) setStroke(strokePx, strokeColor)
    }

fun oval(color: Int, strokeColor: Int? = null, strokePx: Int = 0) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL; setColor(color)
    if (strokeColor != null) setStroke(strokePx, strokeColor)
}

/** NoStack look: black felt, cream paper, the logo's red, and the module colors as accents. */
object Palette {
    const val FELT = 0xFF0B0B0B.toInt()
    const val FELT_2 = 0xFF1A1A1A.toInt()
    const val CREAM = 0xFFF4EFE6.toInt()
    const val PAPER = 0xFFFFFDF8.toInt()
    const val INK = 0xFF0B0B0B.toInt()
    const val INK_DIM = 0xFF6B665E.toInt()
    const val RED = 0xFFE5322D.toInt()
    const val TEAL = 0xFF1FB5A8.toInt()
    const val YELLOW = 0xFFF5C518.toInt()
    const val PINK = 0xFFF27FA8.toInt()
    const val BLUE = 0xFF3B6FE0.toInt()
    const val LILAC = 0xFFA78BDB.toInt()
    const val ORANGE = 0xFFF26A2E.toInt()
    const val CREAM_DIM = 0xFFB9B2A5.toInt()
    const val LINE_DARK = 0x33F4EFE6

    val HEAVY: Typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
    val MONO: Typeface = Typeface.MONOSPACE
}
