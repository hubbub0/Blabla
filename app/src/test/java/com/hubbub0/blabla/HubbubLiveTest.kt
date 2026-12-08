package com.hubbub0.blabla

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Runs only against a local Hubbub preview: HUBBUB_TEST_URL and HUBBUB_TEST_KEY set. */
class HubbubLiveTest {
    @Test fun sendsNoteWithScreenshotToRealHubbubServer() {
        val url = System.getenv("HUBBUB_TEST_URL"); val key = System.getenv("HUBBUB_TEST_KEY")
        assumeTrue(url != null && key != null)
        val c = HubbubClient(url!!, key!!)
        assertEquals("worker", c.call("whoami", JSONObject()).getString("role"))
        // A tiny real JPEG (1x1 white pixel).
        val jpg = java.util.Base64.getDecoder().decode("/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA=")
        val id = c.sendNote("sticky", "BlaBla, test", "Kick drum is too loud.\n\n[Screenshot 1]", listOf(jpg))
        assertTrue(id.startsWith("fb"))
        val fb = c.call("feedback_list", JSONObject().put("project", "sticky")).getJSONArray("feedback").getJSONObject(0)
        println("FEEDBACK: $fb")
        assertTrue(fb.getString("text").startsWith("Kick drum is too loud."))
        assertTrue(fb.getString("text").contains("Screenshot 1: http"))
        assertTrue(fb.optString("media").isNotEmpty())
    }
}
