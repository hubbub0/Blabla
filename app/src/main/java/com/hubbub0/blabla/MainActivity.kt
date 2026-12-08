package com.hubbub0.blabla

import android.Manifest
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/** Setup, settings and history. The real work happens in the floating dock. */
class MainActivity : Activity(), CoroutineScope by MainScope() {

    private lateinit var prefs: Prefs
    private lateinit var store: SessionStore
    private lateinit var root: LinearLayout
    private lateinit var startBtn: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var wakeBox: LinearLayout
    private lateinit var voiceBox: LinearLayout
    @Volatile private var enrolling = false
    private var enrollStatus: String? = null
    private lateinit var engineBox: LinearLayout
    private lateinit var offlineBox: LinearLayout
    private lateinit var routesBox: LinearLayout
    private lateinit var sessionsBox: LinearLayout
    private lateinit var keyStatus: TextView
    private lateinit var hubStatus: TextView
    private var downloading: OfflineModel? = null
    private var downloadPct = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        store = SessionStore(File(filesDir, "sessions"))
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(48)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(Palette.CREAM); addView(root); isFillViewport = true })
        build()
    }

    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() { cancel(); super.onDestroy() }

    // ---------- layout ----------

    private fun build() {
        // Black felt header with the mark and the red slot.
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Palette.FELT)
            setPadding(dp(20), dp(36), dp(20), dp(22))
        }
        val brand = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        brand.addView(ImageView(this).apply { setImageResource(R.drawable.logo_mark) }, LinearLayout.LayoutParams(dp(56), dp(56)))
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
        words.addView(text("BLA", 30f, Palette.CREAM, heavy = true).apply { setLineSpacing(0f, 0.85f) })
        val line2 = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        line2.addView(text("BLA", 30f, Palette.CREAM, heavy = true).apply { setLineSpacing(0f, 0.85f) })
        line2.addView(View(this).apply { background = rounded(Palette.RED, dp(2).toFloat()) },
            LinearLayout.LayoutParams(dp(34), dp(9)).apply { marginStart = dp(10) })
        words.addView(line2)
        brand.addView(words)
        head.addView(brand)
        head.addView(text("Talk while you review. Your notes go where you tell them.", 14f, Palette.CREAM_DIM)
            .apply { setPadding(0, dp(14), 0, 0) })
        root.addView(head)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(18), dp(16), 0) }
        root.addView(body)
        startBtn = bigButton("START STACKY NOTE") { toggleBubble() }
        body.addView(startBtn)

        body.addView(section("Setup", Palette.TEAL))
        setupBox = card(); body.addView(setupBox)

        body.addView(section("Code word", Palette.YELLOW))
        wakeBox = card(); body.addView(wakeBox)

        body.addView(section("Your voice", Palette.TEAL))
        voiceBox = card(); body.addView(voiceBox)

        body.addView(section("Transcription", Palette.PINK))
        engineBox = card(); body.addView(engineBox)
        buildEngineBox()

        body.addView(section("Offline backup", Palette.BLUE))
        offlineBox = card(); body.addView(offlineBox)

        body.addView(section("Send to", Palette.ORANGE))
        routesBox = card(); body.addView(routesBox)

        body.addView(section("Sessions", Palette.LILAC))
        sessionsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(sessionsBox)
    }

    private fun buildEngineBox() {
        engineBox.removeAllViews()
        engineBox.addView(label("Engine"))
        engineBox.addView(choiceRow(listOf(
            Prefs.MODE_CLOUD_FIRST to "Cloud, offline if no signal",
            Prefs.MODE_CLOUD to "Cloud only",
            Prefs.MODE_OFFLINE to "Offline only",
        ), prefs.engineMode) { prefs.engineMode = it; buildEngineBox(); notifyService(BubbleService.ACTION_SETTINGS_CHANGED) })

        engineBox.addView(label("ElevenLabs API key").apply { setPadding(0, dp(14), 0, dp(4)) })
        val keyField = field("Paste your key", singleLine = true).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        engineBox.addView(keyField)
        keyStatus = small(if (prefs.apiKey.isEmpty()) "No key saved yet" else "Key saved, ending ${prefs.apiKey.takeLast(4)}")
        engineBox.addView(keyStatus)
        engineBox.addView(row(
            pill("SAVE KEY", Palette.RED, Palette.CREAM) {
                val v = keyField.text.toString().trim()
                if (v.isNotEmpty()) { prefs.apiKey = v; keyField.setText(""); testKey() }
            },
            pill("TEST") { testKey() },
        ))
        engineBox.addView(label("Model").apply { setPadding(0, dp(14), 0, dp(4)) })
        engineBox.addView(choiceRow(listOf(ScribeTranscriber.MODEL_V3 to "Scribe v3 (best)", ScribeTranscriber.MODEL_V2 to "Scribe v2"), prefs.modelId) {
            prefs.modelId = it; buildEngineBox()
        })
        engineBox.addView(small("About \$0.20 per hour of talking, billed to your ElevenLabs account. Custom words add 20%."))
        engineBox.addView(label("Custom words, one per line").apply { setPadding(0, dp(14), 0, dp(4)) })
        val terms = field("Names Scribe should spell right", singleLine = false).apply { setText(prefs.keytermsRaw); minLines = 4; gravity = Gravity.TOP }
        engineBox.addView(terms)
        engineBox.addView(row(pill("SAVE WORDS") { prefs.keytermsRaw = terms.text.toString(); toast("Saved ${prefs.keyterms.size} words") }))
    }

    private fun refresh() {
        startBtn.text = if (BubbleService.running) "STOP STACKY NOTE" else "START STACKY NOTE"
        startBtn.background = rounded(if (BubbleService.running) Palette.FELT else Palette.RED, dp(12).toFloat())

        setupBox.removeAllViews()
        setupBox.addView(permRow("Microphone", has(Manifest.permission.RECORD_AUDIO)) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })
        setupBox.addView(permRow("Show over other apps", Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        if (Build.VERSION.SDK_INT >= 33) setupBox.addView(permRow("Notifications (keeps it alive)", has(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        })

        buildWakeBox(); buildVoiceBox(); buildOfflineBox(); buildRoutesBox(); buildSessions()
    }

    private fun buildWakeBox() {
        wakeBox.removeAllViews()
        wakeBox.addView(choiceRow(listOf("on" to "Listening", "off" to "Off"), if (prefs.wakeEnabled) "on" else "off") {
            prefs.wakeEnabled = it == "on"; buildWakeBox(); notifyService(BubbleService.ACTION_SETTINGS_CHANGED)
        })
        wakeBox.addView(small("Say it and BlaBla starts recording. Pause and it stops. Say \"send to Claude\" (or any route below) at the end to send it. " +
            "Listening runs on the phone and sends nothing anywhere, but it uses some battery and Android shows the mic dot while the dock is on."))
        wakeBox.addView(label("Code word").apply { setPadding(0, dp(14), 0, dp(4)) })
        val wordField = field("Hey Blah Blah", singleLine = true).apply { setText(prefs.codeWord) }
        wakeBox.addView(wordField)
        wakeBox.addView(row(pill("SAVE WORD") {
            val w = wordField.text.toString().trim()
            when {
                w.split(Regex("\\s+")).size < 2 -> toast("Use two words or more, like \"Hey Blah Blah\", so it doesn't go off by accident")
                !WakeWord.canUse(this, w) -> toast("Use plain letters only")
                else -> { prefs.codeWord = w; toast("Code word is now \"$w\""); notifyService(BubbleService.ACTION_SETTINGS_CHANGED) }
            }
        }))
        wakeBox.addView(label("How easily it hears you").apply { setPadding(0, dp(14), 0, dp(4)) })
        wakeBox.addView(choiceRow(listOf("0" to "Strict", "1" to "Normal", "2" to "Easy"), prefs.sensitivity.toString()) {
            prefs.sensitivity = it.toInt(); buildWakeBox(); notifyService(BubbleService.ACTION_SETTINGS_CHANGED)
        })
        wakeBox.addView(label("Stop after this much quiet").apply { setPadding(0, dp(14), 0, dp(4)) })
        wakeBox.addView(choiceRow(listOf("2" to "2 s", "3" to "3 s", "5" to "5 s", "8" to "8 s"), prefs.silenceSec.toString()) {
            prefs.silenceSec = it.toInt(); buildWakeBox(); notifyService(BubbleService.ACTION_SETTINGS_CHANGED)
        })
    }

    private fun buildVoiceBox() {
        voiceBox.removeAllViews()
        val ready = VoiceFilter.ready(this)
        voiceBox.addView(small("Teach BlaBla your voice once. After that it can leave out anyone else talking near you, " +
            "on the phone, before anything is transcribed or sent. Works on tapped and code word clips."))
        when {
            enrolling -> {
                voiceBox.addView(label("Read this out loud at your normal pace").apply { setPadding(0, dp(12), 0, dp(6)) })
                voiceBox.addView(text(ENROLL_TEXT, 16f, Palette.INK).apply {
                    setLineSpacing(0f, 1.25f); background = rounded(Palette.CREAM, dp(8).toFloat()); setPadding(dp(12), dp(10), dp(12), dp(10))
                })
                voiceBox.addView(small(enrollStatus ?: "Recording…"))
                voiceBox.addView(row(pill("DONE", Palette.RED, Palette.CREAM) { enrolling = false }))
            }
            else -> {
                if (enrollStatus != null) voiceBox.addView(small(enrollStatus!!))
                voiceBox.addView(row(pill(if (VoiceFilter.hasProfile(this)) "RE-RECORD MY VOICE" else "RECORD MY VOICE (30 s)", Palette.FELT, Palette.CREAM) { startEnroll() }))
                if (ready) {
                    voiceBox.addView(label("Only keep my voice").apply { setPadding(0, dp(14), 0, dp(4)) })
                    voiceBox.addView(choiceRow(listOf("on" to "On", "off" to "Off"), if (prefs.voiceFilter) "on" else "off") { prefs.voiceFilter = it == "on"; buildVoiceBox() })
                    voiceBox.addView(label("How picky").apply { setPadding(0, dp(14), 0, dp(4)) })
                    voiceBox.addView(choiceRow(listOf("0" to "Loose", "1" to "Normal", "2" to "Strict"), prefs.voiceStrictness.toString()) { prefs.voiceStrictness = it.toInt(); buildVoiceBox() })
                    voiceBox.addView(small("Loose keeps more of you but lets more of others through. If your own words go missing, pick Loose or re-record in the room you use most."))
                }
            }
        }
    }

    /** Records the enrollment paragraph, fetches the 28 MB voice model if needed, and saves the profile. */
    private fun startEnroll() {
        if (!has(Manifest.permission.RECORD_AUDIO)) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return }
        enrolling = true; enrollStatus = null; buildVoiceBox()
        launch {
            val samples = withContext(Dispatchers.IO) { recordUntilDone(45) }
            buildVoiceBox()
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    if (!VoiceFilter.hasModel(this@MainActivity)) {
                        runOnUiThread { enrollStatus = "Getting the voice model (${VoiceFilter.MODEL_MB} MB)…"; buildVoiceBox() }
                        Downloader.fetch(VoiceFilter.MODEL_URL, VoiceFilter.modelFile(this@MainActivity)) { }
                    }
                    runOnUiThread { enrollStatus = "Learning your voice…"; buildVoiceBox() }
                    VoiceFilter.enroll(this@MainActivity, samples)
                }
            }
            r.onSuccess { sec -> enrollStatus = "Voice saved from ${"%.0f".format(sec)} seconds of speech."; prefs.voiceFilter = true }
                .onFailure { enrollStatus = it.message ?: "Couldn't learn your voice. Try again somewhere quieter." }
            buildVoiceBox()
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordUntilDone(maxSec: Int): FloatArray {
        val buf = ShortArray(1600)
        val out = ShortArray(maxSec * 16000)
        var size = 0
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 16000)
        rec.startRecording()
        try {
            val start = System.currentTimeMillis()
            while (enrolling && System.currentTimeMillis() - start < maxSec * 1000L) {
                val n = minOf(rec.read(buf, 0, buf.size), out.size - size)
                if (n > 0) { System.arraycopy(buf, 0, out, size, n); size += n }
                val left = maxSec - ((System.currentTimeMillis() - start) / 1000).toInt()
                if (n > 0 && size % 16000 < 1600) runOnUiThread { if (enrolling) { enrollStatus = "Recording… tap DONE when you finish ($left s left)"; buildVoiceBox() } }
            }
        } finally { rec.stop(); rec.release(); enrolling = false }
        return FloatArray(size) { out[it] / 32768f }
    }

    private fun buildOfflineBox() {
        offlineBox.removeAllViews()
        offlineBox.addView(small("Speech recognition running on the phone. Used when there's no signal (or always, if you pick Offline only). " +
            "Free and private. Download over Wi-Fi and keep this screen open; a cut-off download picks up where it stopped."))
        for (m in OfflineModel.entries) {
            val installed = m.installed(this)
            val active = prefs.offlineModel == m
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(if (active) Palette.CREAM else Palette.PAPER, dp(10).toFloat(), if (active) Palette.INK else Palette.CREAM_DIM, dp(if (active) 2 else 1))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            }
            c.addView(text("${m.label.uppercase()}  ·  about ${m.approxMb} MB" + if (active) "  ·  IN USE" else "", 14f, Palette.INK, heavy = true))
            c.addView(small(m.note))
            val actions = when {
                downloading == m -> row(small("Downloading… $downloadPct%"))
                installed && active -> row(pill("DELETE", Palette.PAPER, Palette.INK) { deleteModel(m) })
                installed -> row(pill("USE THIS", Palette.FELT, Palette.CREAM) { prefs.offlineModel = m; buildOfflineBox() }, pill("DELETE", Palette.PAPER, Palette.INK) { deleteModel(m) })
                downloading != null -> row(small("Waiting for the other download"))
                else -> row(pill("DOWNLOAD", Palette.BLUE, Palette.CREAM) { download(m) })
            }
            c.addView(actions)
            offlineBox.addView(c)
        }
    }

    private fun buildRoutesBox() {
        routesBox.removeAllViews()
        routesBox.addView(small("Say \"send to\" plus a name at the end of a note, or tap SEND in the notes panel. " +
            "Each send covers everything not sent yet."))
        val colors = listOf(Palette.TEAL, Palette.YELLOW, Palette.PINK, Palette.BLUE, Palette.LILAC, Palette.ORANGE)
        prefs.routes.forEachIndexed { i, r ->
            val c = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(4))
            }
            c.addView(View(this).apply { background = rounded(colors[i % colors.size], dp(3).toFloat()) }, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(10) })
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            t.addView(text(r.name, 16f, Palette.INK, heavy = true))
            t.addView(small(r.summary + if (r.aliases.isNotEmpty()) "  ·  also \"${r.aliases.joinToString("\", \"")}\"" else ""))
            c.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            c.addView(pill("EDIT", Palette.PAPER, Palette.INK) { editRoute(r) })
            routesBox.addView(c)
        }
        routesBox.addView(row(pill("ADD ROUTE", Palette.FELT, Palette.CREAM) { editRoute(null) }))

        routesBox.addView(label("Hubbub key").apply { setPadding(0, dp(18), 0, dp(4)) })
        val hub = field("Worker key, or its whole connector link", singleLine = true).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        routesBox.addView(hub)
        hubStatus = small(if (prefs.hubbubKey.isEmpty()) "Make a worker key in Hubbub's People page and paste it here." else "Key saved, ending ${prefs.hubbubKey.takeLast(4)}")
        routesBox.addView(hubStatus)
        routesBox.addView(row(
            pill("SAVE KEY", Palette.RED, Palette.CREAM) { val v = hub.text.toString().trim(); if (v.isNotEmpty()) { prefs.hubbubKey = v; hub.setText(""); testHubbub() } },
            pill("TEST") { testHubbub() },
        ))
    }

    private fun editRoute(existing: Route?) {
        val r = existing?.copy() ?: Route(name = "", type = Route.TYPE_WEBHOOK)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val name = field("Name you'll say, e.g. Mess Machine", true).apply { setText(r.name) }
        val aliases = field("Other names, comma separated", true).apply { setText(r.aliases.joinToString(", ")) }
        val project = field("Hubbub project id, e.g. mess-machine", true).apply { setText(r.project) }
        val url = field("https://hooks.zapier.com/…", true).apply { setText(r.url); inputType = InputType.TYPE_TEXT_VARIATION_URI }
        var type = r.type
        lateinit var typeRow: LinearLayout
        fun showFields() {
            project.visibility = if (type == Route.TYPE_HUBBUB) View.VISIBLE else View.GONE
            url.visibility = if (type == Route.TYPE_WEBHOOK) View.VISIBLE else View.GONE
        }
        fun buildTypes() {
            typeRow.removeAllViews()
            listOf(Route.TYPE_HUBBUB to "Hubbub", Route.TYPE_CLAUDE to "Claude", Route.TYPE_WEBHOOK to "Webhook", Route.TYPE_COPY to "Copy").forEach { (id, l) ->
                typeRow.addView(pill(l, if (type == id) Palette.CREAM else Palette.INK, if (type == id) Palette.FELT else Palette.PAPER) { type = id; buildTypes(); showFields() })
            }
        }
        typeRow = LinearLayout(this)
        box.addView(label("Name")); box.addView(name)
        box.addView(label("Type").apply { setPadding(0, dp(10), 0, dp(4)) }); box.addView(typeRow)
        box.addView(project); box.addView(url)
        box.addView(label("Also answers to").apply { setPadding(0, dp(10), 0, dp(4)) }); box.addView(aliases)
        buildTypes(); showFields()
        val d = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert).setTitle(if (existing == null) "New route" else "Edit route").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) { toast("Give it a name"); return@setPositiveButton }
                r.name = n; r.type = type
                r.project = project.text.toString().trim(); r.url = url.text.toString().trim()
                r.aliases = aliases.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                prefs.routes = prefs.routes.filter { it.id != r.id } + r
                buildRoutesBox()
            }
            .setNegativeButton("Cancel", null)
        if (existing != null) d.setNeutralButton("Delete") { _, _ -> prefs.routes = prefs.routes.filter { it.id != existing.id }; buildRoutesBox() }
        d.show()
    }

    private fun buildSessions() {
        sessionsBox.removeAllViews()
        val all = store.list().filter { it.entries.isNotEmpty() }
        if (all.isEmpty()) sessionsBox.addView(small("No notes yet."))
        all.forEach { s ->
            val c = card()
            val current = s.id == prefs.currentSessionId
            c.addView(text(SessionFormatter.title(s) + if (current) "  (current)" else "", 15f, Palette.INK, heavy = true))
            val clips = s.entries.count { it.type == Entry.TYPE_TEXT }
            c.addView(small("$clips clips, ${s.shotCount} screenshots" + if (s.failedCount > 0) ", ${s.failedCount} not transcribed" else ""))
            c.addView(text(SessionFormatter.body(s).take(220), 14f, Palette.INK).apply { setPadding(0, dp(8), 0, dp(4)); maxLines = 5 })
            c.addView(row(
                pill("COPY", Palette.RED, Palette.CREAM) { ShareSheet.copy(this, s); toast("Copied") },
                pill("SHARE") { ShareSheet.share(this, s) },
                pill("EDIT") { editSession(s) },
                *(if (!current) arrayOf(pill("RESUME") { prefs.currentSessionId = s.id; notifyService(BubbleService.ACTION_SESSION_CHANGED); refresh(); toast("The dock now adds to this session") }) else emptyArray()),
                pill("DELETE", Palette.PAPER, Palette.INK_DIM) {
                    AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert).setMessage("Delete these notes and their screenshots?")
                        .setPositiveButton("Delete") { _, _ ->
                            s.entries.forEach { e -> Media.delete(this, e.imageUri); e.audioPath?.let { File(it).delete() } }
                            store.delete(s.id)
                            if (current) prefs.currentSessionId = null
                            notifyService(BubbleService.ACTION_SESSION_CHANGED); refresh()
                        }.setNegativeButton("Keep", null).show()
                },
            ))
            sessionsBox.addView(c)
        }
    }

    /** Fix transcription mistakes before sending. One box per note; empty a box to drop that note. */
    private fun editSession(s: Session) {
        val notes = s.entries.filter { it.type == Entry.TYPE_TEXT && it.status == Entry.STATUS_DONE }
        if (notes.isEmpty()) { toast("No finished notes to edit"); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val fields = notes.map { e -> field("", singleLine = false).apply { setText(e.text) }.also { box.addView(it) } }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert).setTitle("Edit notes")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                notes.forEachIndexed { i, e ->
                    val t = fields[i].text.toString().trim()
                    if (t.isEmpty()) s.entries.remove(e) else e.text = t
                }
                store.save(s); notifyService(BubbleService.ACTION_SESSION_CHANGED); refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- actions ----------

    private fun notifyService(action: String) {
        if (BubbleService.running) startService(Intent(this, BubbleService::class.java).setAction(action))
    }

    private fun toggleBubble() {
        if (BubbleService.running) {
            startService(Intent(this, BubbleService::class.java).setAction(BubbleService.ACTION_STOP))
            startBtn.postDelayed({ refresh() }, 300)
            return
        }
        when {
            !has(Manifest.permission.RECORD_AUDIO) -> { toast("Allow the microphone first"); requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
            !Settings.canDrawOverlays(this) -> { toast("Allow BlaBla to show over other apps"); startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            prefs.apiKey.isBlank() && prefs.offlineModel?.installed(this) != true -> toast("Save an ElevenLabs key or download an offline model first")
            else -> {
                startForegroundService(Intent(this, BubbleService::class.java))
                // Stay in front a moment: Android only lets the mic service start while the app is visible.
                startBtn.postDelayed({ refresh(); moveTaskToBack(true) }, 900)
            }
        }
    }

    private fun download(m: OfflineModel) {
        downloading = m; downloadPct = 0; buildOfflineBox()
        launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { Downloader.model(this@MainActivity, m) { p -> runOnUiThread { downloadPct = p; if (downloading == m) buildOfflineBox() } } }
            }
            downloading = null
            r.onSuccess { if (prefs.offlineModel?.installed(this@MainActivity) != true) prefs.offlineModel = m; toast("${m.label} model ready") }
                .onFailure { toast(it.message ?: "Download failed") }
            buildOfflineBox()
        }
    }

    private fun deleteModel(m: OfflineModel) {
        Downloader.delete(this, m)
        if (prefs.offlineModel == m) prefs.offlineModel = OfflineModel.entries.firstOrNull { it.installed(this) }
        buildOfflineBox()
    }

    private fun testKey() {
        val k = prefs.apiKey
        if (k.isBlank()) return
        keyStatus.text = "Checking key…"
        launch {
            val code = withContext(Dispatchers.IO) {
                try { ScribeTranscriber.defaultClient.newCall(Request.Builder().url("https://api.elevenlabs.io/v1/user").header("xi-api-key", k).build()).execute().use { it.code } }
                catch (e: Exception) { -1 }
            }
            keyStatus.text = when (code) {
                200 -> "Key works, ending ${k.takeLast(4)}"
                401 -> "ElevenLabs says this key is not valid"
                -1 -> "No connection, key saved anyway"
                else -> "Key saved. ElevenLabs answered $code, so it may be a restricted key; try a clip."
            }
            keyStatus.setTextColor(when (code) { 200 -> Palette.TEAL; 401 -> Palette.RED; else -> Palette.INK_DIM })
        }
    }

    private fun testHubbub() {
        val (base, key) = HubbubClient.parseKey(prefs.hubbubKey)
        if (key.isBlank()) return
        hubStatus.text = "Checking Hubbub…"
        launch {
            val r = withContext(Dispatchers.IO) { runCatching { HubbubClient(base, key).call("whoami", JSONObject()) } }
            hubStatus.text = r.fold({ "Hubbub key works (${it.optString("role")}, ${it.optString("name")})" }, { it.message ?: "Hubbub didn't answer" })
            hubStatus.setTextColor(if (r.isSuccess) Palette.TEAL else Palette.RED)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults); refresh()
    }

    companion object {
        const val ENROLL_TEXT = "I'm recording my voice so BlaBla knows what I sound like. " +
            "Most days I talk through documents, estimates and messages while I read them on my phone. " +
            "Sometimes there are other people around, so it should keep my words and leave theirs out. " +
            "One, two, three, four, five. The quick brown fox jumps over the lazy dog."
    }

    // ---------- view helpers ----------

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    private fun text(t: String, size: Float, color: Int, heavy: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (heavy) typeface = Palette.HEAVY
    }
    private fun small(t: String) = text(t, 13f, Palette.INK_DIM).apply { setPadding(0, dp(4), 0, dp(4)); setLineSpacing(0f, 1.15f) }
    private fun label(t: String) = text(t.uppercase(), 12f, Palette.INK, heavy = true).apply { letterSpacing = 0.06f }

    private fun section(t: String, shapeColor: Int) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(26), 0, dp(10))
        addView(View(context).apply { background = oval(shapeColor, Palette.INK, dp(2)) }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) })
        addView(text(t.uppercase(), 15f, Palette.INK, heavy = true).apply { letterSpacing = 0.06f })
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Palette.PAPER, dp(12).toFloat(), Palette.INK, dp(2))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
    }

    private fun field(hint: String, singleLine: Boolean) = EditText(this).apply {
        this.hint = hint; setHintTextColor(Palette.CREAM_DIM); setTextColor(Palette.INK); textSize = 15f
        isSingleLine = singleLine
        background = rounded(Palette.CREAM, dp(8).toFloat(), Palette.INK, dp(1))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0)
        views.forEach { addView(it) }
    }

    private fun choiceRow(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        var line = LinearLayout(context); addView(line)
        var used = 0
        options.forEach { (id, l) ->
            if (used + l.length > 30) { line = LinearLayout(context); addView(line); used = 0 }
            used += l.length + 4
            val on = id == selected
            line.addView(pill(l, if (on) Palette.CREAM else Palette.INK, if (on) Palette.FELT else Palette.CREAM) { onPick(id) })
        }
    }

    private fun pill(label: String, color: Int = Palette.INK, bg: Int = Palette.CREAM, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(color); textSize = 13f; typeface = Palette.HEAVY
        background = rounded(bg, dp(8).toFloat(), Palette.INK, dp(1))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8); topMargin = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun bigButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 17f; typeface = Palette.HEAVY; setTextColor(Palette.CREAM); letterSpacing = 0.05f
        gravity = Gravity.CENTER; setPadding(0, dp(17), 0, dp(17))
        background = rounded(Palette.RED, dp(12).toFloat())
        setOnClickListener { onClick() }
    }

    private fun permRow(label: String, granted: Boolean, onGrant: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6))
        addView(text(label, 15f, Palette.INK), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (granted) addView(text("ON", 14f, Palette.TEAL, heavy = true))
        else addView(pill("ALLOW", Palette.CREAM, Palette.RED) { onGrant() })
    }
}
