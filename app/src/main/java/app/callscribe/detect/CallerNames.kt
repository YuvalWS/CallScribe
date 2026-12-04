package app.callscribe.detect

import app.callscribe.data.LabelKind
import app.callscribe.data.RecordingEntity

/**
 * Samsung writes whatever name the Phone app shows into the recording's file name: a contact's name, but also the
 * caller-ID name of a number that isn't a contact (a business, or a number tagged by Samsung's caller ID). The file
 * name can't tell them apart, so a named call is checked against the phone's contacts: a name that matches no
 * contact is [LabelKind.CALLER_ID] (handled like an unknown number). Without the contacts permission nothing
 * changes. Pure — unit-tested.
 */
object CallerNames {
    /**
     * Comparison key: letters and digits only, lower case. File names lose characters Android doesn't allow
     * (/ : * ? " < > |) and Samsung may change spacing, so punctuation and spaces are ignored.
     */
    fun key(name: String): String = name.filter { it.isLetterOrDigit() }.lowercase()

    /** The kind a named call should have, or null when [r] isn't a named call (numbers, private, Samsung labels). */
    fun kindFor(r: RecordingEntity, contactKeys: Set<String>): LabelKind? {
        if (r.labelKind != LabelKind.CONTACT && r.labelKind != LabelKind.CALLER_ID) return null
        val name = r.counterparty?.takeIf { it.isNotBlank() } ?: return null
        val k = key(name)
        if (k.isEmpty()) return null
        return if (k in contactKeys) LabelKind.CONTACT else LabelKind.CALLER_ID
    }

    /** Rows whose kind should change: id → new kind. */
    fun changes(rows: List<RecordingEntity>, contactKeys: Set<String>): Map<Long, LabelKind> =
        rows.mapNotNull { r -> kindFor(r, contactKeys)?.takeIf { it != r.labelKind }?.let { r.id to it } }.toMap()
}
