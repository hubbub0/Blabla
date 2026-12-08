package com.hubbub0.blabla

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/** Invisible screen that shows Android's "allow screen capture" prompt and hands the answer to the bubble. */
class CaptureConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ) {
            startService(Intent(this, BubbleService::class.java)
                .setAction(BubbleService.ACTION_PROJECTION_RESULT)
                .putExtra(BubbleService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(BubbleService.EXTRA_RESULT_DATA, data))
        }
        // Stay visible briefly so the bubble can switch on screen capture while the app counts as in front.
        window.decorView.postDelayed({
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }, 600)
    }

    companion object { private const val REQ = 41 }
}
