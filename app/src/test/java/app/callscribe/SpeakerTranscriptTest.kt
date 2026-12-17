package app.callscribe

import app.callscribe.providers.AnalysisPrompt
import app.callscribe.providers.CallMeta
import app.callscribe.providers.Segment
import app.callscribe.providers.SpeakerTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic text only (public repo). */
class SpeakerTranscriptTest {
    private fun seg(start: Double, end: Double, text: String, sp: String?) = Segment(start, end, text, sp)

    @Test fun mergesTurnsAndLettersByFirstAppearance() {
        val s = listOf(
            seg(0.0, 2.0, "שלום, מדבר דני.", "SPEAKER_02"),
            seg(2.0, 4.0, "היי דני.", "SPEAKER_00"),
            seg(4.0, 9.0, "רציתי לשאול על השקע.", "SPEAKER_00"),
            seg(9.0, 15.0, "בטח, תשלח תמונה.", "SPEAKER_02"),
        )
        assertEquals(
            "A: שלום, מדבר דני.\nB: היי דני. רציתי לשאול על השקע.\nA: בטח, תשלח תמונה.",
            SpeakerTranscript.build(s, "flat"),
        )
    }

    @Test fun strayMinorLabelsBecomeUnsure() {
        val s = listOf(
            seg(0.0, 30.0, "הסבר ארוך.", "SPEAKER_00"),
            seg(30.0, 31.0, "כן.", "SPEAKER_04"),
            seg(31.0, 60.0, "תשובה ארוכה.", "SPEAKER_02"),
            seg(60.0, 61.0, "מצוין.", "SPEAKER_01"),
        )
        val out = SpeakerTranscript.build(s, "flat")
        assertEquals("A: הסבר ארוך.\n?: כן.\nB: תשובה ארוכה.\n?: מצוין.", out)
        assertTrue(SpeakerTranscript.isLabelled(out))
    }

    @Test fun conferenceKeepsThirdRealSpeaker() {
        val s = listOf(
            seg(0.0, 20.0, "one", "S1"), seg(20.0, 40.0, "two", "S2"), seg(40.0, 60.0, "three", "S3"),
        )
        assertEquals("A: one\nB: two\nC: three", SpeakerTranscript.build(s, "flat"))
    }

    @Test fun fallsBackToFlatWithoutSeparation() {
        assertEquals("flat", SpeakerTranscript.build(emptyList(), "flat"))
        assertEquals("flat", SpeakerTranscript.build(listOf(seg(0.0, 5.0, "hi", null)), "flat"))
        assertEquals("flat", SpeakerTranscript.build(listOf(seg(0.0, 5.0, "hi", "S1"), seg(5.0, 6.0, "yo", "S1")), "flat"))
        assertFalse(SpeakerTranscript.isLabelled("שלום"))
    }

    @Test fun promptExplainsSidesAndLabels() {
        assertTrue("may have called or been called" in AnalysisPrompt.SYSTEM)
        assertTrue("first person" in AnalysisPrompt.SYSTEM)
        val meta = CallMeta("דני", null, "CONTACT", 60, "Mon")
        assertTrue("speaker labels" in AnalysisPrompt.user("A: hi\nB: yo", meta))
        assertFalse("speaker labels" in AnalysisPrompt.user("hi yo", meta))
    }
}
