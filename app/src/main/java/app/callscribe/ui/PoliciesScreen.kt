package app.callscribe.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.callscribe.AppGraph
import app.callscribe.data.CallerType
import app.callscribe.data.PolicyEntity
import app.callscribe.data.PolicyTarget
import app.callscribe.data.RelationshipTags
import app.callscribe.pipeline.RetentionWorker
import app.callscribe.rules.PhoneNumbers
import app.callscribe.rules.CallerTypePolicies
import app.callscribe.rules.PolicyChecks
import app.callscribe.rules.RetentionPlan
import kotlinx.coroutines.launch

private val RETENTION_CHOICES = listOf(-1, 1, 7, 30, 90, 180, 365)
private fun retentionLabel(d: Int) = when (d) { -1 -> "Forever"; 1 -> "1 day"; 365 -> "1 year"; else -> "$d days" }

/** Cloud choice label; "same as phone" shows what it resolves to, e.g. "Same as phone (forever)". */
internal fun cloudLabel(p: PolicyEntity) =
    if (p.cloudRetentionDays == PolicyEntity.SAME_AS_LOCAL) "Same as phone (${retentionLabel(p.audioRetentionDays).lowercase()})"
    else retentionLabel(p.cloudRetentionDays)

/** Tag policies need the AI relationship tag on recordings (another branch). Flip on once it lands. */
private const val TAG_POLICIES_ENABLED = false

internal fun callerTypeTitle(t: CallerType) = when (t) {
    CallerType.CONTACT -> "Contacts"
    CallerType.UNKNOWN_NUMBER -> "Unknown numbers"
    CallerType.PRIVATE -> "Private numbers"
    CallerType.SPAM_FRAUD -> "Spam or fraud"
}

@Composable
fun PoliciesScreen(graph: AppGraph, onBack: () -> Unit, openDue: Boolean = false) {
    val s by graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val policies by graph.db.policies().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val drive by graph.drive.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val cloudOn = drive?.let { it.enabled && !it.needsSignIn } == true
    LaunchedEffect(Unit) { graph.db.policies().ensureGroupDefaults() }
    // Every change is checked first: if it would delete existing calls right away, the user decides (RetentionGuard).
    var pending by remember { mutableStateOf<PendingRetentionChange?>(null) }
    fun nowSec() = System.currentTimeMillis() / 1000
    fun guarded(
        title: String, after: suspend (List<PolicyEntity>) -> List<PolicyEntity>,
        apply: suspend () -> Unit, limit: (suspend () -> Unit)? = null,
    ) = scope.launch {
        val impact = RetentionGuard.impactOfPolicies(graph, after(graph.db.policies().all()))
        if (impact.isEmpty) apply()
        else pending = PendingRetentionChange(
            title, impact, apply = { scope.launch { apply() } }, limit = limit?.let { l -> { scope.launch { l() } } },
        )
    }
    val dao = graph.db.policies()
    val save: (PolicyEntity) -> Unit = { p ->
        guarded("Save this change?", { all -> all.map { if (it.id == p.id) p else it } },
            apply = { dao.update(p) }, limit = { dao.update(p.copy(appliesFromSec = nowSec())) })
    }
    val remove: (PolicyEntity) -> Unit = { p ->
        guarded("Remove this policy?", { all -> all.filter { it.id != p.id } }, apply = { dao.delete(p.id) })
    }
    val includeOlder: (PolicyEntity) -> Unit = { p ->
        val all = p.copy(appliesFromSec = 0)
        guarded("Apply to older calls too?", { list -> list.map { if (it.id == p.id) all else it } }, apply = { dao.update(all) })
    }
    val add: (PolicyEntity) -> Unit = { p ->
        guarded("Add this policy?", { all -> all + p }, apply = { dao.insert(p) }, limit = { dao.insert(p.copy(appliesFromSec = nowSec())) })
    }
    /** One change to the "All callers" card is written to all four caller types, as one confirmation. */
    val saveAll: (PolicyEntity) -> Unit = { p ->
        val rows = CallerTypePolicies.applyAll(policies, p)
        guarded("Save this change?", { all -> all.map { a -> rows.firstOrNull { it.id == a.id } ?: a } },
            apply = { rows.forEach { dao.update(it) } },
            limit = { rows.forEach { dao.update(it.copy(appliesFromSec = nowSec())) } })
    }
    val includeOlderAll: (PolicyEntity) -> Unit = { p ->
        val rows = CallerTypePolicies.applyAll(policies, p.copy(appliesFromSec = 0))
        guarded("Apply to older calls too?", { all -> all.map { a -> rows.firstOrNull { it.id == a.id } ?: a } },
            apply = { rows.forEach { dao.update(it) } })
    }
    /** New, more specific policies start from what applied before: the Contacts caller type. */
    val contactBase = policies.firstOrNull { it.callerType == CallerType.CONTACT } ?: PolicyEntity.defaultFor(CallerType.CONTACT)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uri = res.data?.data
        if (res.resultCode != Activity.RESULT_OK || uri == null) return@rememberLauncherForActivityResult
        // Picking a phone number grants one-off read access to that row: no READ_CONTACTS permission needed.
        ctx.contentResolver.query(
            uri, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0) ?: return@use
                val num = PhoneNumbers.normalize(c.getString(1) ?: "").orEmpty()
                add(contactBase.copy(id = 0, callerType = null, displayName = name, numbers = num, transcribe = true, summarize = true, appliesFromSec = 0))
            }
        }
    }

    // Contact groups need READ_CONTACTS, asked only when the user adds the first group policy.
    var hasContacts by remember { mutableStateOf(graph.contactGroups.hasPermission()) }
    var groupChoices by remember { mutableStateOf<List<String>?>(null) }
    val askContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasContacts = granted
        if (granted) scope.launch { groupChoices = graph.contactGroups.titles() }
        if (granted) app.callscribe.detect.WorkScheduler.scanNow(ctx) // re-checks named calls against the contacts
    }
    val groupPolicies = policies.filter { it.target == PolicyTarget.CONTACT_GROUP }.sortedWith(compareBy({ it.priority }, { it.id }))
    fun move(from: Int, to: Int) {
        val list = groupPolicies.toMutableList().apply { add(to, removeAt(from)) }.mapIndexed { i, p -> p.copy(priority = i) }
        guarded("Change the group order?", { all -> all.map { a -> list.firstOrNull { it.id == a.id } ?: a } }, apply = {
            list.forEach { p -> if (groupPolicies.first { it.id == p.id }.priority != p.priority) dao.update(p) }
        })
    }

    Page("Policies", onBack) {
        val st = s ?: return@Page
        SwitchRow("Process new calls automatically", st.autoEnabled) { v -> scope.launch { graph.settings.update { it.copy(autoEnabled = v) } } }
        RetentionDue(graph, startOpen = openDue)
        HorizontalDivider()

        val types = CallerTypePolicies.of(policies)
        val uniform = CallerTypePolicies.uniform(policies)
        var perType by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        SectionWithInfo(
            "Callers",
            "Each call follows exactly one policy, the most specific that matches: a contact's own policy, then a " +
                "contact group, then the caller type. Unknown numbers include Samsung's business and telemarketing " +
                "labels; spam or fraud is what Samsung labels so. Calls marked \"keep forever\" are never deleted. " +
                "Any call can still be transcribed by hand.",
        )
        if (uniform && !perType && types.isNotEmpty()) {
            PolicyCard("All callers", types.first(), cloudOn = cloudOn, onChange = saveAll, onIncludeOlder = includeOlderAll)
            TextButton(onClick = { perType = true }) { Text("Set per caller type") }
        } else {
            types.forEach { p -> PolicyCard(callerTypeTitle(p.callerType!!), p, cloudOn = cloudOn, onChange = save, onIncludeOlder = includeOlder) }
            if (uniform) TextButton(onClick = { perType = false }) { Text("Show as one policy") }
            else {
                var pick by remember { mutableStateOf(false) }
                Column {
                    TextButton(onClick = { pick = true }) { Text("Use one policy for all callers…") }
                    DropdownMenu(expanded = pick, onDismissRequest = { pick = false }) {
                        types.forEach { p ->
                            DropdownMenuItem(text = { Text("Like ${callerTypeTitle(p.callerType!!)}") }, onClick = {
                                pick = false; perType = false; saveAll(p)
                            })
                        }
                    }
                }
            }
        }
        HorizontalDivider()

        if (TAG_POLICIES_ENABLED) {
            Section("Relationship tags (set by AI)")
            Text("Retention only: tags are known after a call is analyzed. A tag policy beats the caller type.", style = MaterialTheme.typography.bodySmall)
            RelationshipTags.ALL.forEach { t ->
                val p = policies.firstOrNull { it.tag == t }
                if (p != null) PolicyCard(RelationshipTags.label(t), p, cloudOn = cloudOn, onChange = save, onIncludeOlder = includeOlder, onDelete = { remove(p) })
                else TextButton(onClick = {
                    add(contactBase.copy(id = 0, callerType = null, tag = t, appliesFromSec = 0))
                }) { Text("+ Policy for \"${RelationshipTags.label(t)}\"") }
            }
            HorizontalDivider()
        }

        SectionWithInfo(
            "Contact groups",
            "Groups from your phone's contacts (Samsung groups and Google Contacts labels). A group beats the caller " +
                "type. If someone is in several groups, the higher one in this list wins.",
        )
        if (groupPolicies.isNotEmpty() && !hasContacts) {
            Text(
                "Contacts access is off: these don't apply.",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { askContacts.launch(Manifest.permission.READ_CONTACTS) }) { Text("Allow contacts access") }
        }
        groupPolicies.forEachIndexed { i, p ->
            PolicyCard(
                p.contactGroup.orEmpty(), p, subtitle = "Priority ${i + 1}", cloudOn = cloudOn, onChange = save, onIncludeOlder = includeOlder, onDelete = { remove(p) },
                onUp = if (i > 0) ({ move(i, i - 1) }) else null,
                onDown = if (i < groupPolicies.lastIndex) ({ move(i, i + 1) }) else null,
            )
        }
        TextButton(onClick = {
            if (hasContacts) scope.launch { groupChoices = graph.contactGroups.titles() }
            else askContacts.launch(Manifest.permission.READ_CONTACTS)
        }) { Text("+ Add contact group") }
        HorizontalDivider()

        SectionWithInfo("Specific contacts", "A contact's own policy beats everything else. You can also add one from a call's page.")
        val contacts = policies.filter { it.target == PolicyTarget.CONTACT }
        contacts.forEach { p ->
            PolicyCard(
                p.displayName.ifBlank { "…" + p.numbers }, p,
                subtitle = p.numbers.takeIf { it.isNotBlank() }?.let { "…$it" }, cloudOn = cloudOn,
                onChange = save, onIncludeOlder = includeOlder, onDelete = { remove(p) },
            )
        }
        TextButton(onClick = { picker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) }) {
            Text("+ Add contact")
        }
    }

    pending?.let { RetentionWarningDialog(it, onDismiss = { pending = null }) }

    groupChoices?.let { all ->
        val used = groupPolicies.mapNotNull { it.contactGroup }.toSet()
        val free = all.filter { it !in used }
        AlertDialog(
            onDismissRequest = { groupChoices = null },
            title = { Text("Add contact group") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (free.isEmpty()) Text(if (all.isEmpty()) "No contact groups found on this phone." else "All groups already have a policy.")
                    free.forEach { title ->
                        TextButton(onClick = {
                            groupChoices = null
                            val next = (groupPolicies.maxOfOrNull { it.priority } ?: -1) + 1
                            add(contactBase.copy(id = 0, callerType = null, contactGroup = title, priority = next, appliesFromSec = 0))
                        }) { Text(title) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { groupChoices = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PolicyCard(
    title: String, p: PolicyEntity, subtitle: String? = null, cloudOn: Boolean = true,
    onChange: (PolicyEntity) -> Unit, onDelete: (() -> Unit)? = null,
    onUp: (() -> Unit)? = null, onDown: (() -> Unit)? = null,
    onIncludeOlder: ((PolicyEntity) -> Unit)? = null,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Bold)
                    subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (onUp != null) IconButton(onClick = onUp) { Icon(Icons.Default.KeyboardArrowUp, "Higher priority") }
                if (onDown != null) IconButton(onClick = onDown) { Icon(Icons.Default.KeyboardArrowDown, "Lower priority") }
                if (onDelete != null) IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Remove") }
            }
            if (p.target != PolicyTarget.TAG) {
                CheckRow("Transcribe automatically", p.transcribe) { onChange(p.copy(transcribe = it, summarize = p.summarize && it)) }
                CheckRow("Summarize & judge spam", p.summarize, enabled = p.transcribe) { onChange(p.copy(summarize = it)) }
            }
            DaysRow("Keep recording on phone", p.audioRetentionDays) { onChange(p.copy(audioRetentionDays = it)) }
            CheckRow("Also delete transcript & summary", p.textRetentionDays >= 0) {
                onChange(p.copy(textRetentionDays = if (it) maxOf(p.audioRetentionDays, 30) else -1))
            }
            if (p.textRetentionDays >= 0) DaysRow("Keep text", p.textRetentionDays, allowForever = false) { onChange(p.copy(textRetentionDays = it)) }
            if (cloudOn) CloudRow(p) { onChange(p.copy(cloudRetentionDays = it)) }
            // Only worth saying while the policy deletes something.
            if (p.appliesFromSec > 0 && (p.audioRetentionDays >= 0 || p.textRetentionDays >= 0 || (cloudOn && p.cloudRetentionDays >= 0))) {
                Text(
                    "Deletes only calls from ${Fmt.date(p.appliesFromSec)} on.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (onIncludeOlder != null) TextButton(onClick = { onIncludeOlder(p) }) { Text("Apply to older calls too") }
            }
            PolicyChecks.warnings(p, cloudOn).forEach {
                Text("\u26A0 $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
        }
    }
}

@Composable
private fun DaysRow(label: String, days: Int, allowForever: Boolean = true, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Column {
            TextButton(onClick = { open = true }) { Text(retentionLabel(days)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                RETENTION_CHOICES.filter { allowForever || it >= 0 }.forEach { d ->
                    DropdownMenuItem(text = { Text(retentionLabel(d)) }, onClick = { open = false; onPick(d) })
                }
            }
        }
    }
}

@Composable
private fun CloudRow(p: PolicyEntity, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Keep in Drive backup", Modifier.weight(1f))
        Column {
            TextButton(onClick = { open = true }) { Text(cloudLabel(p)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("Same as phone") }, onClick = { open = false; onPick(PolicyEntity.SAME_AS_LOCAL) })
                RETENTION_CHOICES.forEach { d ->
                    DropdownMenuItem(text = { Text(retentionLabel(d)) }, onClick = { open = false; onPick(d) })
                }
            }
        }
    }
}

/**
 * What retention would delete right now, inside Policies: a one-line summary that expands to the lists and the
 * buttons. Recordings go to the system trash (recoverable for 30 days) after Android's confirmation.
 */
@Composable
private fun RetentionDue(graph: AppGraph, startOpen: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<RetentionPlan?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(startOpen) }
    val policies by graph.db.policies().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    suspend fun refresh() { plan = RetentionWorker.currentPlan(graph) }
    LaunchedEffect(policies) { refresh() }

    val trashLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val p = plan ?: return@rememberLauncherForActivityResult
        scope.launch {
            if (res.resultCode == Activity.RESULT_OK) {
                val now = System.currentTimeMillis()
                p.trashAudio.forEach { r -> graph.db.recordings().update(r.copy(audioDeletedAt = now, fileMissing = true, updatedAt = now)) }
                message = "Moved ${p.trashAudio.size} recordings to the trash (recoverable for 30 days)."
            } else message = "Cancelled — nothing was deleted."
            refresh()
        }
    }

    val p = plan ?: return
    val audio = p.trashAudio.size
    val text = p.deleteText.size
    if (audio == 0 && text == 0 && message == null) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (audio == 0 && text == 0) "Nothing is due for deletion"
                    else "Due for deletion: " + listOfNotNull(
                        "$audio recordings".takeIf { audio > 0 }, "$text transcripts".takeIf { text > 0 },
                    ).joinToString(", "),
                    Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
                )
                if (audio + text > 0) TextButton(onClick = { open = !open }) { Text(if (open) "Hide" else "Review") }
            }
            if (open && audio > 0) {
                Text("%.1f MB, moved to the system trash (recoverable for 30 days).".format(p.audioBytes / 1e6), style = MaterialTheme.typography.bodySmall)
                p.trashAudio.take(50).forEach { r -> Text("• ${Fmt.title(r)} · ${Fmt.time(r.callTimeSec)}", style = MaterialTheme.typography.bodySmall) }
                if (audio > 50) Text("… and ${audio - 50} more", style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    val uris = p.trashAudio.map { Uri.parse(it.uri) }
                    val pi = MediaStore.createTrashRequest(ctx.contentResolver, uris, true)
                    trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                }) { Text("Move $audio to trash") }
                TextButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:${ctx.packageName}"))) }) {
                    Text("Skip Android's confirmation next time")
                }
            }
            if (open && text > 0) {
                Button(onClick = {
                    scope.launch { val n = RetentionWorker.deleteText(graph, p); message = "Deleted text of $n calls."; refresh() }
                }) { Text("Delete text of $text calls") }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
