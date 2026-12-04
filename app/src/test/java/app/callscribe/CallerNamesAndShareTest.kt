package app.callscribe

import app.callscribe.data.CallerType
import app.callscribe.data.LabelKind
import app.callscribe.data.RecordingEntity
import app.callscribe.detect.CallerNames
import app.callscribe.ui.ShareText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerNamesTest {
    private fun rec(id: Long, kind: LabelKind, cp: String?) = RecordingEntity(
        id = id, contentHash = "h$id", mediaId = id, uri = "", displayName = "", relativePath = "", sizeBytes = 0,
        durationMs = 0, dateAddedSec = 0, dateModifiedSec = 0, counterparty = cp, samsungLabel = null, labelKind = kind, callTimeSec = 0,
    )

    private val contacts = setOf("dana levi", "אמא", "dr. cohen / clinic").map(CallerNames::key).toSet()

    @Test fun namesNotInContactsAreCallerId() {
        assertEquals(LabelKind.CONTACT, CallerNames.kindFor(rec(1, LabelKind.CONTACT, "Dana Levi"), contacts))
        assertEquals(LabelKind.CONTACT, CallerNames.kindFor(rec(2, LabelKind.CONTACT, "אמא"), contacts))
        // File names lose "/" and Samsung may change spacing.
        assertEquals(LabelKind.CONTACT, CallerNames.kindFor(rec(3, LabelKind.CONTACT, "Dr. Cohen  clinic"), contacts))
        assertEquals(LabelKind.CALLER_ID, CallerNames.kindFor(rec(4, LabelKind.CONTACT, "Pizza Place"), contacts))
    }

    @Test fun becomesAContactAgainOnceSaved() {
        assertEquals(LabelKind.CONTACT, CallerNames.kindFor(rec(1, LabelKind.CALLER_ID, "Dana Levi"), contacts))
    }

    @Test fun numbersAndLabelsAreLeftAlone() {
        assertNull(CallerNames.kindFor(rec(1, LabelKind.UNKNOWN_NUMBER, "0541234567"), contacts))
        assertNull(CallerNames.kindFor(rec(2, LabelKind.SPAM, "Suspected spam"), contacts))
        assertNull(CallerNames.kindFor(rec(3, LabelKind.PRIVATE, null), contacts))
    }

    @Test fun onlyChangesAreReported() {
        val rows = listOf(rec(1, LabelKind.CONTACT, "Dana Levi"), rec(2, LabelKind.CONTACT, "Some Shop"), rec(3, LabelKind.CALLER_ID, "Other Shop"))
        assertEquals(mapOf(2L to LabelKind.CALLER_ID), CallerNames.changes(rows, contacts))
    }

    @Test fun callerIdFollowsTheUnknownNumbersPolicy() {
        assertEquals(CallerType.UNKNOWN_NUMBER, CallerType.of(LabelKind.CALLER_ID))
    }
}

class ShareTextTest {
    private val base = RecordingEntity(
        id = 1, contentHash = "h", mediaId = 1, uri = "", displayName = "", relativePath = "", sizeBytes = 0,
        durationMs = 65_000, dateAddedSec = 0, dateModifiedSec = 0, counterparty = "Dana", samsungLabel = null,
        labelKind = LabelKind.CONTACT, callTimeSec = 0,
    )

    @Test fun nothingToShareBeforeProcessing() {
        assertTrue(ShareText.parts(base).isEmpty())
    }

    @Test fun transcriptWithSpeakers() {
        val r = base.copy(
            transcriptText = "שלום מה נשמע טוב",
            transcriptJson = """[{"start":0.0,"end":1.0,"text":" שלום","speaker":"A"},{"start":1.0,"end":2.0,"text":"מה נשמע","speaker":"A"},""" +
                """{"start":62.0,"end":63.0,"text":"טוב","speaker":"B"}]""",
        )
        assertEquals(listOf(ShareText.Part.TRANSCRIPT), ShareText.parts(r))
        assertEquals("דובר 1 · 0:00\nשלום\nמה נשמע\n\nדובר 2 · 1:02\nטוב", ShareText.transcript(r))
        assertTrue(ShareText.build(r, ShareText.Part.TRANSCRIPT).startsWith("Dana · "))
    }

    @Test fun summaryAndBoth() {
        val r = base.copy(transcriptText = "טקסט", verdict = "spam", spamConfidence = 0.9, category = "sales",
            callerIntent = "מכירה", summary = "הציעו ביטוח")
        assertEquals(listOf(ShareText.Part.SUMMARY, ShareText.Part.TRANSCRIPT, ShareText.Part.BOTH), ShareText.parts(r))
        assertEquals("ספאם · 90% · sales\n\nמכירה\n\nהציעו ביטוח", ShareText.summary(r))
        val both = ShareText.build(r, ShareText.Part.BOTH)
        assertTrue(both.contains("הציעו ביטוח") && both.contains("טקסט"))
    }
}
