package app.callscribe.providers

/**
 * The transcript as the AI sees it: one line per speaker turn ("A: …", "B: …"), so it can tell who said what.
 *
 * ivrit.ai's speaker separation is noisy on phone calls: the two real voices are mostly right, but short replies get
 * stray extra labels, and a segment sometimes holds both sides. So only labels with a real share of the speaking
 * time get a letter; the rest are marked "?". Pure — unit-tested.
 */
object SpeakerTranscript {
    /** A label needs this share of the speaking time to count as a real speaker (the two biggest always do). */
    const val MIN_SHARE = 0.15

    /** Speaker-labelled lines, or [flat] when there are no segments or fewer than two speakers. */
    fun build(segments: List<Segment>, flat: String): String {
        val labelled = segments.filter { it.speaker != null && it.text.isNotBlank() }
        val time = labelled.groupBy { it.speaker!! }.mapValues { (_, s) -> s.sumOf { (it.end - it.start).coerceAtLeast(0.0) } }
        if (time.size < 2) return flat
        val total = time.values.sum().takeIf { it > 0 } ?: return flat
        val ranked = time.entries.sortedByDescending { it.value }.map { it.key }
        val main = ranked.filterIndexed { i, k -> i < 2 || time.getValue(k) / total >= MIN_SHARE }.toSet()
        // Letters in order of first appearance, so "A" is whoever spoke first.
        val letters = labelled.map { it.speaker!! }.distinct().filter { it in main }
            .withIndex().associate { (i, k) -> k to ('A' + i).toString() }

        val out = StringBuilder()
        var last: String? = null
        for (seg in segments) {
            val text = seg.text.trim()
            if (text.isEmpty()) continue
            val who = seg.speaker?.let { letters[it] } ?: "?"
            if (who == last) out.append(' ').append(text)
            else {
                if (out.isNotEmpty()) out.append('\n')
                out.append(who).append(": ").append(text)
                last = who
            }
        }
        return out.toString()
    }

    /** True when [text] came out of [build] with labels (not the flat fallback). */
    fun isLabelled(text: String) = text.startsWith("A: ") || text.startsWith("?: ")
}
