package app.callscribe.ui

import android.content.Context
import android.content.Intent
import app.callscribe.data.RecordingEntity
import app.callscribe.providers.Segment
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Plain text of a call's summary and transcript, for the Share button. Pure — unit-tested. */
object ShareText {
    private val json = Json { ignoreUnknownKeys = true }

    fun header(r: RecordingEntity) = "${Fmt.title(r)} · ${Fmt.time(r.callTimeSec)} · ${Fmt.duration(r.durationMs)}"

    /** Verdict line, caller intent and summary; null before the call is analyzed. */
    fun summary(r: RecordingEntity): String? {
        if (r.verdict == null && r.summary == null) return null
        val verdict = r.verdict?.let { v ->
            val pct = ((r.spamConfidence ?: 0.0) * 100).toInt()
            val word = when (v) { "spam" -> "ספאם"; "not_spam" -> "לא ספאם"; else -> "לא ברור" }
            listOfNotNull("$word · $pct%", r.category, r.relationship?.he).joinToString(" · ")
        }
        return listOfNotNull(verdict, r.callerIntent?.takeIf { it.isNotBlank() }, r.summary?.takeIf { it.isNotBlank() })
            .joinToString("\n\n")
    }

    /** The transcript, with a "דובר N · m:ss" line whenever the speaker changes; null before transcription. */
    fun transcript(r: RecordingEntity): String? {
        val text = r.transcriptText ?: return null
        val segments = r.transcriptJson?.let {
            runCatching { json.decodeFromString(ListSerializer(Segment.serializer()), it) }.getOrNull()
        }.orEmpty()
        if (segments.isEmpty()) return text
        val speakers = segments.mapNotNull { it.speaker }.distinct()
        if (speakers.isEmpty()) return segments.joinToString("\n") { it.text.trim() }
        val out = StringBuilder()
        var last: String? = null
        for (seg in segments) {
            if (seg.speaker != null && seg.speaker != last) {
                val t = seg.start.toInt()
                if (out.isNotEmpty()) out.append("\n\n")
                out.append("דובר ${speakers.indexOf(seg.speaker) + 1} · ${t / 60}:${"%02d".format(t % 60)}\n")
                last = seg.speaker
            } else if (out.isNotEmpty()) out.append('\n')
            out.append(seg.text.trim())
        }
        return out.toString()
    }

    enum class Part(val label: String) { SUMMARY("Summary"), TRANSCRIPT("Full transcript"), BOTH("Summary and transcript") }

    /** What can be shared for [r], in menu order. */
    fun parts(r: RecordingEntity): List<Part> {
        val s = summary(r) != null
        val t = r.transcriptText != null
        return buildList {
            if (s) add(Part.SUMMARY)
            if (t) add(Part.TRANSCRIPT)
            if (s && t) add(Part.BOTH)
        }
    }

    fun build(r: RecordingEntity, part: Part): String {
        val body = when (part) {
            Part.SUMMARY -> summary(r).orEmpty()
            Part.TRANSCRIPT -> transcript(r).orEmpty()
            Part.BOTH -> "${summary(r).orEmpty()}\n\n— תמלול —\n\n${transcript(r).orEmpty()}"
        }
        return "${header(r)}\n\n$body"
    }

    /** Opens Android's share sheet. */
    fun share(ctx: Context, r: RecordingEntity, part: Part) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "${part.label}: ${header(r)}")
            .putExtra(Intent.EXTRA_TEXT, build(r, part))
        runCatching { ctx.startActivity(Intent.createChooser(send, "Share ${part.label.lowercase()}")) }
    }
}
