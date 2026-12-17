package app.callscribe

import app.callscribe.data.CallerType
import app.callscribe.data.PolicyEntity
import app.callscribe.rules.CallerTypePolicies
import app.callscribe.rules.PolicyChecks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerTypePoliciesTest {
    private val same = CallerType.entries.mapIndexed { i, t ->
        PolicyEntity(id = i + 1L, callerType = t, transcribe = true, summarize = true, audioRetentionDays = 30, appliesFromSec = i * 100L)
    }
    private val contact = PolicyEntity(id = 50, displayName = "Mom", numbers = "541234567", transcribe = false, summarize = false)

    @Test fun equalCallerTypesShowAsOne() {
        assertTrue(CallerTypePolicies.uniform(same + contact)) // start dates and contact policies don't count
        assertFalse(CallerTypePolicies.uniform(same.mapIndexed { i, p -> if (i == 0) p.copy(transcribe = false) else p }))
        assertTrue(CallerTypePolicies.uniform(emptyList()))
    }

    @Test fun applyAllKeepsEachRowsIdentity() {
        val mixed = same.mapIndexed { i, p -> if (i == 0) p.copy(transcribe = false) else p }
        val out = CallerTypePolicies.applyAll(mixed + contact, mixed[2].copy(audioRetentionDays = 7))
        assertEquals(same.map { it.id }, out.map { it.id })
        assertEquals(CallerType.entries, out.map { it.callerType })
        assertTrue(out.all { it.transcribe && it.audioRetentionDays == 7 })
        assertTrue(CallerTypePolicies.uniform(out))
    }

    @Test fun cloudWarningOnlyWithBackupOn() {
        val p = PolicyEntity(callerType = CallerType.CONTACT, transcribe = true, summarize = true, audioRetentionDays = 90, cloudRetentionDays = 30)
        assertTrue(PolicyChecks.warnings(p, cloudOn = true).any { "cloud" in it })
        assertFalse(PolicyChecks.warnings(p, cloudOn = false).any { "cloud" in it })
    }
}
