package com.hubbub0.blabla

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTest {
    private val terms = ScribeTranscriber.cleanKeyterms(Prefs.DEFAULT_KEYTERMS + "\nAeryl\nJohn Morey")

    @Test fun fixesOfflineMishearingsFromTheWordList() {
        // Real offline outputs from testing Parakeet and Whisper.
        assertEquals("Move the pricing table up to page 2. Send to Hubbub.", WordFixer.fix("Move the pricing table up to page 2. Send to hubbub.", terms))
        assertEquals("send to Hubbub.", WordFixer.fix("send to Habob.", terms))
        assertEquals("Call Aeryl about the Shoomadoggie estimate for Island Terrace in Poulsbo, and send the Kitsap Bank B to John Morey by Friday.",
            WordFixer.fix("Call Errol about the Schumadagi estimate for Island Terrace in Palspo, and send the Kitsap Bank B to John Morray by Friday.", terms))
    }

    @Test fun leavesEverydayWordsAlone() {
        for (t in listOf("We have several groups to call.", "Put it on the table by Friday.", "Can we swap in the vector version?", "The hobby shop is closed."))
            assertEquals(t, WordFixer.fix(t, terms))
    }

    @Test fun keepsOwnersVoiceAndShortRepliesThatFollowIt() {
        // Scores from testing: owner ~0.85, other voices ~0.1, owner's short "Okay." 0.40.
        val keep = VoiceFilter.decide(listOf(2.1f, 2.0f, 2.0f, 2.5f, 0.4f), listOf(0.874f, 0.139f, 0.846f, -0.064f, 0.404f), 0.5f)
        assertArrayEquals(booleanArrayOf(true, false, true, false, false), keep)
        val keep2 = VoiceFilter.decide(listOf(2.1f, 0.4f, 0.5f), listOf(0.874f, 0.35f, 0.32f), 0.5f)
        assertArrayEquals(booleanArrayOf(true, true, true), keep2)
        assertArrayEquals(booleanArrayOf(false), VoiceFilter.decide(listOf(0.4f), listOf(0.45f), 0.5f))
    }

    @Test fun chunksAtPausesUnderTheLimit() {
        val segs = (0 until 10).map { Segment(it * 16000 * 9, FloatArray(16000 * 8)) } // ten 8 s stretches
        val chunks = Speech.chunks(segs, maxSec = 25f)
        assertEquals(4, chunks.size) // 3+3+3+1 stretches
        chunks.forEach { assert(it.size / 16000f <= 25f) }
    }

    @Test fun normalizesToUnitLength() {
        val v = VoiceFilter.normalize(floatArrayOf(3f, 4f))
        assertEquals(1f, VoiceFilter.cosine(v, v), 1e-6f)
        assertEquals(0.6f, v[0], 1e-6f)
    }
}
