package com.hubbub0.blabla

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.TimeZone

class CoreTest {
    private lateinit var server: MockWebServer
    private lateinit var audio: File

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        audio = File.createTempFile("clip", ".m4a").apply { writeBytes(ByteArray(2000) { 1 }) }
    }
    @After fun tearDown() { server.shutdown(); audio.delete() }

    private fun scribe(terms: List<String> = listOf("Shoomadoggie", "Serval")) =
        ScribeTranscriber("key123", ScribeTranscriber.MODEL_V3, terms, "en", server.url("/").toString().trimEnd('/'))

    @Test fun sendsExpectedRequestAndParsesText() {
        server.enqueue(MockResponse().setBody("""{"language_code":"en","text":"  Call Shoomadoggie tomorrow. ","words":[]}"""))
        assertEquals("Call Shoomadoggie tomorrow.", scribe().transcribe(audio))
        val req = server.takeRequest()
        assertEquals("/v1/speech-to-text", req.path)
        assertEquals("key123", req.getHeader("xi-api-key"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("name=\"model_id\"\r\nContent-Length: 9\r\n\r\nscribe_v3"))
        assertTrue(body.contains("name=\"keyterms\"\r\nContent-Length: 12\r\n\r\nShoomadoggie"))
        assertTrue(body.contains("name=\"language_code\""))
        assertTrue(body.contains("name=\"file\"; filename=\"${audio.name}\""))
    }

    @Test fun dropsKeytermsWhenRejected() {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"detail":"keyterms invalid"}"""))
        server.enqueue(MockResponse().setBody("""{"text":"ok"}"""))
        assertEquals("ok", scribe().transcribe(audio))
        server.takeRequest()
        assertFalse(server.takeRequest().body.readUtf8().contains("keyterms"))
    }

    @Test fun fallsBackToV2WhenV3Unavailable() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":"invalid model_id"}"""))
        server.enqueue(MockResponse().setBody("""{"text":"fallback"}"""))
        assertEquals("fallback", scribe(emptyList()).transcribe(audio))
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains("scribe_v2"))
    }

    @Test fun badKeyIsNotRetriable() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        try { scribe().transcribe(audio); fail() } catch (e: TranscriptionException) { assertFalse(e.retriable) }
    }

    @Test fun serverErrorIsRetriable() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        try { scribe().transcribe(audio); fail() } catch (e: TranscriptionException) { assertTrue(e.retriable) }
    }

    @Test fun noConnectionIsRetriable() {
        server.shutdown()
        try { scribe().transcribe(audio); fail() } catch (e: TranscriptionException) { assertTrue(e.retriable) }
    }

    @Test fun cleansKeyterms() {
        val raw = "Serval\n\n  Shoomadoggie \n[bad]\nthis term has way too many words in it\nServal\n" + "x".repeat(51)
        assertEquals(listOf("Serval", "Shoomadoggie", "bad"), ScribeTranscriber.cleanKeyterms(raw))
        assertEquals(100, ScribeTranscriber.cleanKeyterms((1..150).joinToString("\n") { "t$it" }).size)
    }

    @Test fun formatsSessionWithShotsAndStatuses() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        val s = Session(startedAt = 1796361000000L) // Dec 3 2026 9:10 PM Pacific
        s.entries += Entry(type = Entry.TYPE_TEXT, text = "The intro is too long.")
        s.entries += Entry(type = Entry.TYPE_SHOT, shotNo = 1)
        s.entries += Entry(type = Entry.TYPE_TEXT, status = Entry.STATUS_PENDING)
        s.entries += Entry(type = Entry.TYPE_TEXT, status = Entry.STATUS_FAILED)
        assertEquals(
            "BlaBla, Thu Dec 3, 9:10 PM\n\nThe intro is too long.\n\n[Screenshot 1]\n\n[transcribing...]\n\n[clip not transcribed yet]",
            SessionFormatter.full(s, Locale.US))
    }

    @Test fun storeRoundTrips() {
        val dir = Files.createTempDirectory("sessions").toFile()
        val store = SessionStore(dir)
        val s = Session()
        s.entries += Entry(type = Entry.TYPE_TEXT, text = "hello", audioPath = null)
        s.entries += Entry(type = Entry.TYPE_SHOT, imageUri = "content://x/1", shotNo = 1)
        store.save(s)
        val back = store.load(s.id)!!
        assertEquals(2, back.entries.size)
        assertEquals("content://x/1", back.imageUris.single())
        assertEquals(null, back.entries[0].audioPath)
        assertEquals(1, store.list().size)
        dir.deleteRecursively()
    }
}
