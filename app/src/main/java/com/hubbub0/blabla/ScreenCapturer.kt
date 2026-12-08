package com.hubbub0.blabla

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.view.WindowManager

/**
 * Holds one screen-capture session open so screenshots need only one "Allow"
 * per review session. Android asks again if the session ends (screen lock,
 * another app capturing, or the user stopping it from the status bar).
 */
class ScreenCapturer(private val context: Context, private val onStopped: () -> Unit) {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val lock = Any()
    private var latest: Image? = null

    val isActive get() = projection != null

    fun start(resultCode: Int, data: Intent): Boolean {
        stop(notify = false)
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(resultCode, data) ?: return false
        val t = HandlerThread("vb-capture").apply { start() }
        val h = Handler(t.looper)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop(notify = true) }
        }, h)

        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val w = bounds.width(); val hgt = bounds.height()
        val dpi = context.resources.displayMetrics.densityDpi
        val r = ImageReader.newInstance(w, hgt, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            synchronized(lock) { latest?.close(); latest = img }
        }, h)
        display = p.createVirtualDisplay("vb-capture", w, hgt, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h)
        projection = p; reader = r; thread = t; handler = h
        return true
    }

    /** Newest full frame as a bitmap, or null if nothing has been drawn yet. */
    fun grab(): Bitmap? = synchronized(lock) {
        val img = latest ?: return null
        try { toBitmap(img) } catch (e: Exception) { null }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * img.width
        val padded = Bitmap.createBitmap(img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        padded.copyPixelsFromBuffer(plane.buffer)
        return if (rowPadding == 0) padded
        else Bitmap.createBitmap(padded, 0, 0, img.width, img.height).also { padded.recycle() }
    }

    fun stop(notify: Boolean = false) {
        val wasActive = projection != null
        synchronized(lock) { latest?.close(); latest = null }
        display?.release(); display = null
        reader?.close(); reader = null
        val p = projection; projection = null
        try { p?.stop() } catch (_: Exception) {}
        thread?.quitSafely(); thread = null; handler = null
        if (notify && wasActive) onStopped()
    }
}
