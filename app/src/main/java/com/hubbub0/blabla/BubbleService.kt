package com.hubbub0.blabla

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.hypot

/**
 * The floating dock. A foreground service, so it keeps listening and recording
 * while another app (the document under review) has the whole screen.
 */
class BubbleService : Service(), CoroutineScope by MainScope(), AudioEngine.Listener {

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var store: SessionStore
    private lateinit var audio: AudioEngine
    private lateinit var capturer: ScreenCapturer
    private lateinit var transcriber: TranscriptionRouter
    private lateinit var session: Session
    private val main = Handler(Looper.getMainLooper())
    private var tone: ToneGenerator? = null

    // Dock
    private var dock: DragLayout? = null
    private lateinit var dockLp: WindowManager.LayoutParams
    private lateinit var micBtn: FrameLayout
    private lateinit var micIcon: ImageView
    private lateinit var wakeDot: View
    private lateinit var timerText: TextView
    private lateinit var badge: TextView
    // Other windows
    private var panel: View? = null
    private var panelBody: TextView? = null
    private var panelSub: TextView? = null
    private var panelRetry: TextView? = null
    private var routeRow: LinearLayout? = null
    private var toast: View? = null
    private var closeTarget: View? = null
    private var dockHidden = false
    private var pendingShot = false
    private var projectionGranted = false
    private var handsFreeClip = false
    private var wakeOn = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        store = SessionStore(File(filesDir, "sessions"))
        audio = AudioEngine(File(filesDir, "clips"), this)
        capturer = ScreenCapturer(this) { main.post { onCaptureStopped() } }
        transcriber = TranscriptionRouter(this, prefs)
        tone = try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55) } catch (e: Exception) { null }
        session = loadSession()
        session.entries.filter { it.status == Entry.STATUS_PENDING }.forEach { it.status = Entry.STATUS_FAILED; it.error = "Interrupted" }
        createChannel()
        if (!goForeground()) { stopSelf(); return }
        running = true
        applySettings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_TOGGLE_DOCK -> if (dockHidden || dock == null) showDock() else hideDock()
            ACTION_PROJECTION_RESULT -> onProjectionResult(
                intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED),
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA))
            ACTION_SESSION_CHANGED -> { session = loadSession(); refresh() }
            ACTION_SETTINGS_CHANGED -> { applySettings(); refresh() }
            else -> showDock()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        audio.shutdown()
        capturer.stop()
        tone?.release()
        removeAll()
        cancel()
        super.onDestroy()
    }

    private fun loadSession() = prefs.currentSessionId?.let { store.load(it) } ?: Session().also { startSession(it) }

    /** Code word on or off, silence length. Loading the listener takes a moment, so it runs off the main thread. */
    private fun applySettings() {
        audio.silenceToStopMs = prefs.silenceSec.coerceIn(1, 10) * 1000
        val want = prefs.wakeEnabled
        launch {
            audio.setListening(false)
            withContext(Dispatchers.IO) { audio.swapWake(null) }
            if (want) {
                val w = withContext(Dispatchers.IO) {
                    runCatching { WakeWord(this@BubbleService, prefs.codeWord, prefs.sensitivity) }
                }
                w.onSuccess { audio.swapWake(it); audio.setListening(true); wakeOn = true }
                    .onFailure { wakeOn = false; flash(it.message ?: "Code word didn't start", Palette.YELLOW) }
            } else wakeOn = false
            updateWakeDot()
            goForeground()
        }
    }

    // ---------- audio callbacks ----------

    override fun onCodeWord() {
        if (audio.isRecording) return
        beep(ToneGenerator.TONE_PROP_BEEP)
        dock?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        startRecording(handsFree = true)
        flash("Listening. Pause to finish, or say \"send to …\" at the end.")
    }

    override fun onAutoStopped(file: File?) {
        setMicIdle()
        if (file == null) { flash("Didn't hear anything", Palette.CREAM_DIM); return }
        beep(ToneGenerator.TONE_PROP_ACK)
        finishClip(file)
    }

    override fun onError(message: String) { setMicIdle(); flash(message, Palette.YELLOW) }

    private fun beep(t: Int) { try { tone?.startTone(t, 140) } catch (_: Exception) {} }

    // ---------- foreground + notification ----------

    private fun goForeground(): Boolean {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (projectionGranted) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return try { ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types); true }
        catch (e: Exception) { false }
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "BlaBla", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val toggle = PendingIntent.getService(this, 1, Intent(this, BubbleService::class.java).setAction(ACTION_TOGGLE_DOCK), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, BubbleService::class.java).setAction(ACTION_STOP), flags)
        val text = when {
            wakeOn -> "Listening for \"${prefs.codeWord}\""
            projectionGranted -> "Screenshots allowed this session"
            else -> "Tap the dock to talk"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("BlaBla is on")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, "Show / hide", toggle)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun shutdown() {
        if (audio.isRecording) stopRecording()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- windows ----------

    private fun overlayParams(w: Int, h: Int, touchable: Boolean = true) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private val screenW get() = resources.displayMetrics.widthPixels
    private val screenH get() = resources.displayMetrics.heightPixels

    private fun icon(res: Int, color: Int, size: Int) = ImageView(this).apply {
        setImageResource(res); setColorFilter(color, PorterDuff.Mode.SRC_IN)
        layoutParams = FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER)
    }

    private fun showDock() {
        dockHidden = false
        dock?.let { it.visibility = View.VISIBLE; return }
        val d = DragLayout(this)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.FELT, dp(18).toFloat(), Palette.CREAM, dp(2))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dp(6).toFloat()
        }
        micIcon = icon(R.drawable.ic_mic, Palette.CREAM, 26)
        wakeDot = View(this).apply { background = oval(Palette.TEAL, Palette.FELT, dp(2)); visibility = View.GONE }
        micBtn = FrameLayout(this).apply {
            background = rounded(Palette.RED, dp(14).toFloat())
            addView(micIcon)
            addView(wakeDot, FrameLayout.LayoutParams(dp(13), dp(13), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(3), dp(3), 0) })
            setOnClickListener { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); toggleRecord() }
            // Long press: hands-free clip that ends by itself when you pause, same as the code word.
            setOnLongClickListener {
                if (!audio.isRecording) { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); beep(ToneGenerator.TONE_PROP_BEEP); startRecording(handsFree = true); flash("Hands-free. Pause to finish.") }
                true
            }
            contentDescription = "Record. Long press for hands-free"
        }
        pill.addView(micBtn, LinearLayout.LayoutParams(dp(52), dp(52)))
        timerText = TextView(this).apply {
            setTextColor(Palette.CREAM); textSize = 14f; typeface = Palette.MONO
            setPadding(dp(8), 0, dp(2), 0); visibility = View.GONE
        }
        pill.addView(timerText)
        pill.addView(squareButton(R.drawable.ic_camera, "Screenshot") { takeShot() },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(6) })
        val notes = FrameLayout(this)
        notes.addView(squareButton(R.drawable.ic_notes, "Notes") { togglePanel() }, FrameLayout.LayoutParams(dp(44), dp(44)))
        badge = TextView(this).apply {
            setTextColor(Palette.INK); textSize = 10f; typeface = Palette.HEAVY
            gravity = Gravity.CENTER; background = oval(Palette.YELLOW); visibility = View.GONE
        }
        notes.addView(badge, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END))
        pill.addView(notes, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4) })
        d.addView(pill)

        dockLp = overlayParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dockLp.x = if (prefs.dockX >= 0) prefs.dockX else screenW - dp(170)
        dockLp.y = if (prefs.dockY >= 0) prefs.dockY else screenH / 3
        wm.addView(d, dockLp)
        dock = d
        updateWakeDot()
        refresh()
    }

    private fun squareButton(icon: Int, desc: String, onClick: () -> Unit) = FrameLayout(this).apply {
        background = rounded(Palette.FELT_2, dp(12).toFloat(), Palette.LINE_DARK, dp(1))
        addView(icon(icon, Palette.CREAM, 22))
        contentDescription = desc
        setOnClickListener { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onClick() }
    }

    private fun updateWakeDot() { if (dock != null) wakeDot.visibility = if (wakeOn && !audio.isRecording) View.VISIBLE else View.GONE }

    private fun hideDock() { dockHidden = true; dock?.visibility = View.GONE; closePanel() }

    private fun removeAll() {
        listOf(dock, panel, toast, closeTarget).forEach { v -> v?.let { try { wm.removeView(it) } catch (_: Exception) {} } }
        dock = null; panel = null; toast = null; closeTarget = null
    }

    /** Lets the whole dock be dragged while its buttons still take taps. Drop it on the X to close. */
    @SuppressLint("ViewConstructor")
    private inner class DragLayout(ctx: Context) : FrameLayout(ctx) {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f; private var downY = 0f
        private var startX = 0; private var startY = 0
        private var dragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = dockLp.x; startY = dockLp.y; dragging = false }
                MotionEvent.ACTION_MOVE -> if (!dragging && hypot(ev.rawX - downX, ev.rawY - downY) > slop) {
                    dragging = true; showCloseTarget(); return true
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = dockLp.x; startY = dockLp.y; dragging = false }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && hypot(ev.rawX - downX, ev.rawY - downY) > slop) { dragging = true; showCloseTarget() }
                    if (dragging) {
                        dockLp.x = (startX + (ev.rawX - downX)).toInt().coerceIn(0, screenW - width)
                        dockLp.y = (startY + (ev.rawY - downY)).toInt().coerceIn(0, screenH - height)
                        wm.updateViewLayout(this, dockLp)
                        closeTarget?.alpha = if (overCloseTarget(this)) 1f else 0.6f
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                    dragging = false
                    val close = overCloseTarget(this)
                    hideCloseTarget()
                    if (close) { shutdown(); return true }
                    dockLp.x = if (dockLp.x + width / 2 < screenW / 2) dp(8) else screenW - width - dp(8)
                    wm.updateViewLayout(this, dockLp)
                    prefs.dockX = dockLp.x; prefs.dockY = dockLp.y
                }
            }
            return true
        }
    }

    private fun showCloseTarget() {
        if (closeTarget != null) return
        val size = dp(64)
        val v = FrameLayout(this).apply {
            background = oval(Palette.FELT, Palette.RED, dp(3))
            addView(icon(R.drawable.ic_close, Palette.CREAM, 28))
            alpha = 0.6f
        }
        val lp = overlayParams(size, size, touchable = false)
        lp.x = (screenW - size) / 2; lp.y = screenH - size - dp(48)
        wm.addView(v, lp); closeTarget = v
    }

    private fun hideCloseTarget() { closeTarget?.let { try { wm.removeView(it) } catch (_: Exception) {} }; closeTarget = null }

    private fun overCloseTarget(v: View): Boolean {
        val cx = dockLp.x + v.width / 2f; val cy = dockLp.y + v.height / 2f
        return hypot(cx - screenW / 2f, cy - (screenH - dp(80).toFloat())) < dp(90)
    }

    private fun flash(msg: String, color: Int = Palette.CREAM) {
        toast?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        val box = LinearLayout(this).apply {
            background = rounded(Palette.FELT, dp(10).toFloat(), Palette.LINE_DARK, dp(1))
            setPadding(0, 0, dp(12), 0)
            elevation = dp(4).toFloat()
        }
        box.addView(View(this).apply { background = rounded(Palette.RED, dp(2).toFloat()) },
            LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(10) })
        box.addView(TextView(this).apply {
            text = msg; setTextColor(color); textSize = 13f
            maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(9), 0, dp(9)); maxWidth = (screenW * 0.78f).toInt()
        })
        val lp = overlayParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, touchable = false)
        val d = dock
        if (d != null && d.visibility == View.VISIBLE) {
            val below = dockLp.y + d.height + dp(8)
            lp.y = if (below + dp(80) < screenH) below else (dockLp.y - dp(72)).coerceAtLeast(0)
            lp.x = (dockLp.x + d.width - (screenW * 0.82f).toInt()).coerceAtLeast(dp(8)).coerceAtMost(dockLp.x)
        } else { lp.x = dp(16); lp.y = dp(80) }
        wm.addView(box, lp); toast = box
        main.postDelayed({ if (toast === box) { try { wm.removeView(box) } catch (_: Exception) {}; toast = null } }, 3800)
    }

    // ---------- panel ----------

    private fun togglePanel() { if (panel == null) openPanel() else closePanel() }

    private fun openPanel() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.CREAM, dp(16).toFloat(), Palette.INK, dp(2))
            elevation = dp(8).toFloat()
            clipToOutline = true
        }
        // Black header band with the red slot, like NoStack's forms.
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.FELT, dp(14).toFloat())
            setPadding(dp(14), dp(10), dp(8), dp(10))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val brand = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        brand.addView(TextView(this).apply { text = "BLABLA"; setTextColor(Palette.CREAM); textSize = 15f; typeface = Palette.HEAVY; letterSpacing = 0.04f })
        brand.addView(View(this).apply { background = rounded(Palette.RED, dp(1).toFloat()) },
            LinearLayout.LayoutParams(dp(18), dp(5)).apply { marginStart = dp(8) })
        titles.addView(brand)
        panelSub = TextView(this).apply { setTextColor(Palette.CREAM_DIM); textSize = 12f }
        titles.addView(panelSub)
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(squareButton(R.drawable.ic_close, "Close notes") { closePanel() }, LinearLayout.LayoutParams(dp(40), dp(40)))
        card.addView(header)

        val scroll = ScrollView(this)
        panelBody = TextView(this).apply {
            setTextColor(Palette.INK); textSize = 15f; setLineSpacing(0f, 1.25f); setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        scroll.addView(panelBody)
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        routeRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; setPadding(dp(12), 0, dp(12), 0) }
        card.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(routeRow) })

        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), dp(12)) }
        row.addView(blockButton("SEND", Palette.RED, Palette.CREAM) { toggleRouteRow() })
        row.addView(blockButton("COPY") { ShareSheet.copy(this, session); flash("Copied") })
        row.addView(blockButton("UNDO") { undoLast() })
        panelRetry = blockButton("RETRY", Palette.YELLOW, Palette.INK) { retryFailed() }
        row.addView(panelRetry)
        row.addView(blockButton("NEW") { newSession() })
        card.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })

        val h = (screenH * 0.52f).toInt()
        val lp = overlayParams(screenW - dp(24), h)
        lp.x = dp(12); lp.y = screenH - h - dp(24)
        wm.addView(card, lp); panel = card
        refresh()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun blockButton(label: String, bg: Int = Palette.FELT, fg: Int = Palette.CREAM, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(fg); textSize = 13f; typeface = Palette.HEAVY; letterSpacing = 0.05f
        gravity = Gravity.CENTER
        background = rounded(bg, dp(8).toFloat())
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = dp(8); topMargin = dp(8) }
        setOnClickListener { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onClick() }
    }

    private fun toggleRouteRow() {
        val r = routeRow ?: return
        if (r.visibility == View.VISIBLE) { r.visibility = View.GONE; return }
        r.removeAllViews()
        val colors = listOf(Palette.TEAL, Palette.YELLOW, Palette.PINK, Palette.BLUE, Palette.LILAC, Palette.ORANGE)
        prefs.routes.forEachIndexed { i, route ->
            r.addView(blockButton(route.name.uppercase(), colors[i % colors.size], Palette.INK) {
                r.visibility = View.GONE; sendTo(route)
            })
        }
        r.addView(blockButton("SHARE…", Palette.PAPER, Palette.INK) { r.visibility = View.GONE; closePanel(); ShareSheet.share(this, session) })
        r.visibility = View.VISIBLE
    }

    private fun closePanel() {
        panel?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panel = null; panelBody = null; panelSub = null; panelRetry = null; routeRow = null
    }

    private fun refresh() {
        val pending = session.pendingCount
        if (dock != null) { badge.visibility = if (pending > 0) View.VISIBLE else View.GONE; badge.text = pending.toString() }
        panelBody?.text = SessionFormatter.body(session).ifEmpty {
            if (wakeOn) "Nothing yet. Say \"${prefs.codeWord}\" or tap the red button." else "Nothing yet. Tap the red button and start talking."
        }
        val clips = session.entries.count { it.type == Entry.TYPE_TEXT }
        val unsent = session.entries.count { !it.sent && it.status == Entry.STATUS_DONE }
        panelSub?.text = buildString {
            append("$clips clip${if (clips == 1) "" else "s"}, ${session.shotCount} screenshot${if (session.shotCount == 1) "" else "s"}")
            if (pending > 0) append(", $pending transcribing")
            if (unsent in 1 until session.entries.size) append(", $unsent not sent")
        }
        panelRetry?.let { it.visibility = if (session.failedCount > 0) View.VISIBLE else View.GONE; it.text = "RETRY ${session.failedCount}" }
    }

    // ---------- recording ----------

    private val tick = object : Runnable {
        override fun run() {
            if (!audio.isRecording) return
            val s = ((System.currentTimeMillis() - audio.startedAt) / 1000).toInt()
            timerText.text = (if (handsFreeClip) "◉ " else "") + "%d:%02d".format(s / 60, s % 60)
            micBtn.alpha = if (s % 2 == 0) 1f else 0.78f
            main.postDelayed(this, 500)
        }
    }

    private fun toggleRecord() { if (audio.isRecording) stopRecording() else startRecording(handsFree = false) }

    private fun startRecording(handsFree: Boolean) {
        if (prefs.apiKey.isBlank() && prefs.offlineModel?.installed(this) != true) {
            flash("Add an ElevenLabs key or download the offline model in the app", Palette.YELLOW)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        try { audio.startClip(handsFree) } catch (e: Exception) { flash("Mic is busy: ${e.message}", Palette.YELLOW); return }
        handsFreeClip = handsFree
        if (dock == null) showDock()
        micIcon.setImageResource(R.drawable.ic_stop)
        timerText.text = "0:00"; timerText.visibility = View.VISIBLE
        updateWakeDot()
        main.post(tick)
    }

    private fun setMicIdle() {
        if (dock == null) return
        micIcon.setImageResource(R.drawable.ic_mic); micBtn.alpha = 1f
        timerText.visibility = View.GONE
        updateWakeDot()
    }

    private fun stopRecording() {
        val f = audio.stopClip()
        setMicIdle()
        if (f == null) { flash("Too short, nothing saved", Palette.CREAM_DIM); return }
        finishClip(f)
    }

    private fun finishClip(f: File) {
        val entry = Entry(type = Entry.TYPE_TEXT, status = Entry.STATUS_PENDING, audioPath = f.absolutePath)
        session.entries.add(entry); store.save(session); refresh()
        transcribe(session, entry)
    }

    private fun transcribe(s: Session, e: Entry, quiet: Boolean = false) {
        val path = e.audioPath ?: return
        e.status = Entry.STATUS_PENDING; e.error = null
        refresh()
        launch {
            val result = withContext(Dispatchers.IO) { runCatching { transcriber.transcribe(File(path)) } }
            result.onSuccess { r ->
                var text = VoiceCommands.stripLeadingCodeWord(r.text, prefs.codeWord)
                var route: Route? = null
                VoiceCommands.parse(text)?.let { cmd ->
                    val match = VoiceCommands.match(cmd.routeQuery, prefs.routes)
                    if (match != null) { route = match; text = cmd.remaining }
                    else if (!quiet) flash("No route called \"${cmd.routeQuery}\". Note kept.", Palette.YELLOW)
                }
                File(path).delete(); e.audioPath = null; e.engine = r.engine
                val droppedNote = if (r.droppedSec >= 1f) " (left out ${"%.0f".format(r.droppedSec)}s of other voices)" else ""
                if (text.isBlank()) {
                    s.entries.remove(e)
                    if (route == null && !quiet) flash(if (r.engine == "filtered") "Only heard other voices, nothing kept" else "Didn't catch any words", Palette.CREAM_DIM)
                } else {
                    e.text = text; e.status = Entry.STATUS_DONE
                    if (!quiet) flash((if (r.engine == "offline") "✓ offline: " else "✓ ") + text + droppedNote)
                }
                route?.let { pendingRoutes[s.id] = it }
                store.save(s); refresh()
                maybeSendQueued(s)
                if (!quiet && s === session) s.entries.filter { it.status == Entry.STATUS_FAILED }.forEach { transcribe(s, it, quiet = true) }
            }.onFailure { err ->
                e.status = Entry.STATUS_FAILED
                e.error = err.message
                store.save(s); refresh()
                if (!quiet) flash(err.message ?: "Transcription failed. Clip saved.", Palette.YELLOW)
                // A queued "send to …" shouldn't wait forever on a clip that failed; send what's ready.
                maybeSendQueued(s)
            }
        }
    }

    /** A spoken "send to …" waits until every earlier clip in the session has finished transcribing. */
    private val pendingRoutes = HashMap<String, Route>()

    private fun maybeSendQueued(s: Session) {
        val route = pendingRoutes[s.id] ?: return
        if (s.pendingCount > 0) return
        pendingRoutes.remove(s.id)
        sendTo(route, s)
    }

    private fun sendTo(route: Route, s: Session = session) {
        val entries = s.toSend
        if (entries.isEmpty()) { flash("Nothing to send yet"); return }
        flash("Sending to ${route.name}…")
        launch {
            val network = route.type == Route.TYPE_HUBBUB || route.type == Route.TYPE_WEBHOOK
            val r = if (network) withContext(Dispatchers.IO) { runCatching { Sender.send(this@BubbleService, prefs, route, s, entries) } }
                    else runCatching { Sender.send(this@BubbleService, prefs, route, s, entries) }
            r.onSuccess { msg ->
                entries.forEach { it.sent = true }
                store.save(s); refresh()
                flash("✓ $msg", Palette.TEAL)
            }.onFailure { flash(it.message ?: "Couldn't send to ${route.name}", Palette.YELLOW) }
        }
    }

    private fun retryFailed() {
        val failed = session.entries.filter { it.status == Entry.STATUS_FAILED }
        if (failed.isEmpty()) return
        flash("Retrying ${failed.size}")
        failed.forEachIndexed { i, e -> transcribe(session, e, quiet = i > 0) }
    }

    // ---------- screenshots ----------

    private fun takeShot() {
        if (!capturer.isActive) {
            pendingShot = true
            startActivity(Intent(this, CaptureConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val views = listOfNotNull(dock, panel, toast)
        views.forEach { it.visibility = View.INVISIBLE }
        launch {
            delay(320)
            var bmp = capturer.grab()
            if (bmp == null) { delay(300); bmp = capturer.grab() }
            views.forEach { if (it !== dock || !dockHidden) it.visibility = View.VISIBLE }
            if (bmp == null) { flash("Couldn't grab the screen. Try again.", Palette.YELLOW); return@launch }
            val uri = withContext(Dispatchers.IO) { Media.saveScreenshot(this@BubbleService, bmp).also { bmp.recycle() } }
            if (uri == null) { flash("Couldn't save the screenshot", Palette.YELLOW); return@launch }
            val no = (session.entries.maxOfOrNull { it.shotNo } ?: 0) + 1
            session.entries.add(Entry(type = Entry.TYPE_SHOT, imageUri = uri.toString(), shotNo = no))
            store.save(session); refresh()
            flash("Screenshot $no saved")
        }
    }

    private fun onProjectionResult(code: Int, data: Intent?) {
        if (code != Activity.RESULT_OK || data == null) { pendingShot = false; flash("Screenshots need that permission", Palette.YELLOW); return }
        projectionGranted = true
        if (!goForeground()) { projectionGranted = false; flash("Android blocked screen capture. Try again.", Palette.YELLOW); return }
        val ok = try { capturer.start(code, data) } catch (e: Exception) { false }
        if (!ok) { projectionGranted = false; goForeground(); flash("Screen capture didn't start", Palette.YELLOW); return }
        if (pendingShot) { pendingShot = false; launch { delay(700); takeShot() } }
    }

    private fun onCaptureStopped() { projectionGranted = false; if (running) goForeground() }

    // ---------- session actions ----------

    private fun undoLast() {
        val e = session.entries.removeLastOrNull() ?: return
        if (e.type == Entry.TYPE_SHOT) Media.delete(this, e.imageUri)
        e.audioPath?.let { File(it).delete() }
        store.save(session); refresh()
        flash(if (e.type == Entry.TYPE_SHOT) "Removed screenshot ${e.shotNo}" else "Removed last clip")
    }

    private fun newSession() {
        if (session.entries.isEmpty()) { flash("This session is already empty"); return }
        startSession(Session())
        closePanel(); refresh()
        flash("New session started. The last one is saved in the app.")
    }

    private fun startSession(s: Session) { session = s; store.save(s); prefs.currentSessionId = s.id }

    companion object {
        const val ACTION_STOP = "blabla.STOP"
        const val ACTION_TOGGLE_DOCK = "blabla.TOGGLE"
        const val ACTION_PROJECTION_RESULT = "blabla.PROJECTION"
        const val ACTION_SESSION_CHANGED = "blabla.SESSION_CHANGED"
        const val ACTION_SETTINGS_CHANGED = "blabla.SETTINGS_CHANGED"
        const val EXTRA_RESULT_CODE = "code"
        const val EXTRA_RESULT_DATA = "data"
        private const val CHANNEL = "blabla"
        private const val NOTIF_ID = 7
        @Volatile var running = false
            private set
    }
}
