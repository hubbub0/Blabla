package com.hubbub0.blabla

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BlaBlaTest {
    private val tok = PieceTokenizer(File("src/main/assets/kws/vocab.tsv").readLines())

    @Test fun tokenizerMatchesSentencePiece() {
        // Expected splits come from SentencePiece itself on the model's bpe.model.
        val expected = mapOf(
            "HEY STACKY" to "▁HE Y ▁STA CK Y", "STACKY" to "▁STA CK Y", "OK STACKY NOTE" to "▁O K ▁STA CK Y ▁NOT E",
            "HEY GORDON" to "▁HE Y ▁GO R D ON", "HELLO WORLD" to "▁HE LL O ▁WORLD", "JARVIS" to "▁JA R VI S",
            "COMPUTER" to "▁COMP U TER", "YO HUBBUB" to "▁ Y O ▁HU B B U B", "SHOOMADOGGIE" to "▁S HO OM AD O G G I E",
            "LETS GO" to "▁LET S ▁GO",
        )
        for ((phrase, pieces) in expected) assertEquals(phrase, pieces, tok.encode(phrase)!!.joinToString(" "))
        assertEquals("▁HE Y ▁STA CK Y @HEY_STACKY", tok.keywordLine("hey, Stacky!"))
        assertNull(tok.encode("123"))
    }

    @Test fun parsesSendCommands() {
        val c = VoiceCommands.parse("The intro is too long. Move the table up. Send to Hubbub.")!!
        assertEquals("Hubbub", c.routeQuery)
        assertEquals("The intro is too long. Move the table up.", c.remaining)
        assertEquals("Claude", VoiceCommands.parse("Hey Stacky, send this to Claude")!!.routeQuery)
        assertEquals("", VoiceCommands.parse("Send it to Claude.")!!.remaining)
        assertEquals("Mess Machine", VoiceCommands.parse("Kick is too loud, send over to the Mess Machine!")!!.routeQuery)
        assertNull(VoiceCommands.parse("We should send the invoice tomorrow."))
        assertNull(VoiceCommands.parse("I'll send Gloria the schedule"))
    }

    @Test fun matchesRoutesThroughMisspellings() {
        val routes = Route.defaults() + Route(name = "Mess Machine", type = Route.TYPE_HUBBUB, project = "mess-machine")
        // Whisper heard "Hubbub" as these in testing.
        for (heard in listOf("Habob", "hubobe", "Hubbub", "hub bub", "Hubub")) assertEquals(heard, "Hubbub", VoiceCommands.match(heard, routes)?.name)
        assertEquals("Claude", VoiceCommands.match("Clawed", routes)?.name)
        assertEquals("Claude", VoiceCommands.match("Cloud", routes)?.name)
        assertEquals("Mess Machine", VoiceCommands.match("mess machines", routes)?.name)
        assertEquals("Clipboard", VoiceCommands.match("copy", routes)?.name)
        assertNull(VoiceCommands.match("Gloria", routes))
    }

    @Test fun stripsCodeWordAtStart() {
        assertEquals("Move the logo left.", VoiceCommands.stripLeadingCodeWord("Hey Stacky, move the logo left.", "Hey Stacky"))
        assertEquals("Move the logo left.", VoiceCommands.stripLeadingCodeWord("Hey stacking. Move the logo left.", "Hey Stacky"))
        assertEquals("Hey there", VoiceCommands.stripLeadingCodeWord("Hey there", "Hey Stacky"))
    }

    @Test fun wavRoundTrips() {
        val f = File.createTempFile("wavtest", ".wav")
        val w = WavWriter(f)
        val samples = ShortArray(1600) { (it * 20 - 16000).toShort() }
        w.write(samples, samples.size)
        assertEquals(100, w.close())
        assertEquals(44 + 3200, f.length().toInt())
        val back = WavWriter.readFloats(f)
        assertArrayEquals(FloatArray(1600) { samples[it] / 32768f }, back, 1e-6f)
        f.delete()
    }

    @Test fun parsesHubbubKeys() {
        assertEquals(HubbubClient.DEFAULT_BASE to "hb_w_abc", HubbubClient.parseKey(" hb_w_abc "))
        assertEquals("https://x.netlify.app" to "hb_w_abc", HubbubClient.parseKey("https://x.netlify.app/k/hb_w_abc/mcp"))
    }

    @Test fun hubbubClientSendsJsonRpcAndReadsToolResults() {
        val server = MockWebServer(); server.start()
        server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"{\"feedback\":{\"id\":\"fb_1\"}}"}]}}"""))
        val c = HubbubClient(server.url("/").toString().trimEnd('/'), "hb_w_k")
        val r = c.call("feedback_add", JSONObject().put("project", "sticky").put("by", "BlaBla").put("text", "hi"))
        assertEquals("fb_1", r.getJSONObject("feedback").getString("id"))
        val req = server.takeRequest()
        assertEquals("/mcp", req.path)
        assertEquals("Bearer hb_w_k", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("tools/call", body.getString("method"))
        assertEquals("feedback_add", body.getJSONObject("params").getString("name"))
        server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{"isError":true,"content":[{"type":"text","text":"{\"error\":\"This key is not for x\"}"}]}}"""))
        try { c.call("feedback_add", JSONObject()); throw AssertionError() } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("not for x")) }
        server.shutdown()
    }

    @Test fun sendCoversOnlyUnsentNotes() {
        val s = Session()
        s.entries += Entry(type = Entry.TYPE_TEXT, text = "a", sent = true)
        s.entries += Entry(type = Entry.TYPE_TEXT, text = "b")
        s.entries += Entry(type = Entry.TYPE_TEXT, status = Entry.STATUS_PENDING)
        assertEquals(listOf("b"), s.toSend.map { it.text })
        s.entries[1].sent = true
        assertEquals(listOf("a", "b"), s.toSend.map { it.text })
        assertNotNull(Route.defaults().firstOrNull { it.type == Route.TYPE_HUBBUB && it.project == "sticky" })
    }
}
