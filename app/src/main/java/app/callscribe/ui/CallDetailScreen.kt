package app.callscribe.ui

import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.outlined.Label as OutlinedLabel
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.Share
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.callscribe.AppGraph
import app.callscribe.data.PolicyEntity
import app.callscribe.data.RecordingEntity
import app.callscribe.data.Relationship
import app.callscribe.data.Status
import app.callscribe.detect.WorkScheduler
import app.callscribe.pipeline.ProcessWorker
import app.callscribe.providers.AnalysisPrompt
import app.callscribe.providers.Segment
import app.callscribe.rules.PhoneNumbers
import app.callscribe.rules.ContactGroupIndex
import app.callscribe.rules.PolicyResolver
import app.callscribe.rules.keptForever
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallDetailScreen(graph: AppGraph, id: Long, onBack: () -> Unit, onSetup: () -> Unit, onPolicies: () -> Unit) {
    val r by graph.db.recordings().observe(id).collectAsStateWithLifecycle(initialValue = null)
    val settings by graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingKeep by remember { mutableStateOf<PendingRetentionChange?>(null) }
    pendingKeep?.let { RetentionWarningDialog(it, onDismiss = { pendingKeep = null }) }
    var askDelete by remember { mutableStateOf(false) }
    // Android asks the user to confirm moving another app's recording to the trash; only then is the call removed.
    val trash = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { res ->
        val rec = r ?: return@rememberLauncherForActivityResult
        if (res.resultCode == android.app.Activity.RESULT_OK) scope.launch { removeCall(ctx, graph, rec); onBack() }
    }
    if (askDelete) r?.let { rec ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askDelete = false },
            title = { Text("Delete this call?") },
            text = {
                Text(
                    "The recording moves to the phone's trash (you can restore it from there for 30 days). Its transcript and " +
                        "summary are deleted from CallScribe, and its Google Drive backup copy at the next backup." +
                        if (rec.keepForever) " This call is marked Keep forever." else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = false
                    if (rec.fileMissing || rec.uri.isBlank()) scope.launch { removeCall(ctx, graph, rec); onBack() }
                    else {
                        val pi = android.provider.MediaStore.createTrashRequest(ctx.contentResolver, listOf(android.net.Uri.parse(rec.uri)), true)
                        trash.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Cancel") } },
        )
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(r?.let(Fmt::title) ?: "") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                r?.let { rec -> ShareMenu(rec) }
                IconButton(onClick = { askDelete = true }) { Icon(Icons.Default.Delete, "Delete call") }
            },
        )
    }) { pad ->
        val rec = r ?: return@Scaffold
        val s = settings ?: return@Scaffold
        val transcriberReady = graph.providers.transcriber(s)?.isConfigured() == true
        val analyzerReady = graph.providers.analyzer(s)?.isConfigured() == true
        val busy = rec.status in setOf(Status.QUEUED, Status.TRANSCRIBING, Status.ANALYZING)

        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("${Fmt.time(rec.callTimeSec)} · ${Fmt.duration(rec.durationMs)} · ${rec.samsungLabel ?: Fmt.label(rec.labelKind)}")
            // Keep forever and the Drive copy: what happens to this call's data, as rows of one style.
            Column {
                StatusRow(
                    if (rec.keepForever) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                    if (rec.keepForever) "Kept forever: retention never deletes this call" else "Keep forever (protect from retention)",
                    highlight = rec.keepForever,
                    onClick = { toggleKeep(scope, graph, rec) { pendingKeep = it } },
                )
                TagRow(graph, rec)
                BackupMark(graph, rec)
            }
            if (!rec.fileMissing) AudioPlayer(rec.uri)

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!transcriberReady) {
                    Button(onClick = onSetup) { Text("Set up transcription") }
                } else {
                    Button(enabled = !busy && !rec.fileMissing, onClick = {
                        scope.launch { processNow(ctx, graph, rec) }
                    }) { Text(if (rec.transcriptText == null) "Transcribe" else "Re-transcribe") }
                }
                if (rec.transcriptText != null && !analyzerReady) {
                    OutlinedButton(onClick = onSetup) { Text("Set up AI summary") }
                } else if (rec.transcriptText != null) {
                    OutlinedButton(enabled = !busy, onClick = {
                        scope.launch { graph.db.recordings().setStatus(rec.id, Status.QUEUED) }
                        WorkScheduler.enqueueProcess(ctx, rec.id, setOf(ProcessWorker.STEP_ANALYZE), force = true)
                    }) { Text(if (rec.verdict == null) "Analyze" else "Re-analyze") }
                }
                if (s.webhookUrl.isNotBlank()) {
                    OutlinedButton(enabled = !rec.fileMissing, onClick = {
                        WorkScheduler.enqueueProcess(ctx, rec.id, setOf(ProcessWorker.STEP_EXPORT), force = true)
                    }) { Text(if (rec.exportedAt == null) "Export" else "Export again") }
                }
            }

            if (busy) {
                Text(Fmt.status(rec.status) + (rec.error?.let { " ($it)" } ?: ""))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (rec.status == Status.FAILED) {
                Text("Failed: ${rec.error}", color = MaterialTheme.colorScheme.error)
            } else if (rec.status == Status.SKIPPED_BY_RULE) {
                Text("Skipped by your automatic-processing rules. You can still transcribe it manually.", style = MaterialTheme.typography.bodySmall)
            }

            if (rec.verdict != null) AnalysisCard(rec)
            if (rec.transcriptText != null) TranscriptCard(rec)
            CostCard(rec)
            CallerRules(graph, rec, onPolicies)
            Text(rec.displayName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AnalysisCard(r: RecordingEntity) {
    Card(colors = CardDefaults.cardColors(containerColor = verdictColor(r.verdict) ?: MaterialTheme.colorScheme.surfaceVariant)) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { SelectionContainer {
            Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val pct = ((r.spamConfidence ?: 0.0) * 100).toInt()
                val v = when (r.verdict) { "spam" -> "ספאם"; "not_spam" -> "לא ספאם"; else -> "לא ברור" }
                val tag = r.relationship?.let { " · ${it.he}" }.orEmpty()
                Text("$v · $pct% · ${r.category}$tag", fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.Black)
                r.callerIntent?.let { Text(it, color = androidx.compose.ui.graphics.Color.Black) }
                r.summary?.let { Text(it, color = androidx.compose.ui.graphics.Color.Black) }
            }
        } }
    }
}

/** Share icon: summary, full transcript, or both (whatever the call has), as plain text to any app. */
@Composable
private fun ShareMenu(r: RecordingEntity) {
    val ctx = LocalContext.current
    val parts = ShareText.parts(r)
    if (parts.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.Share, "Share") }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            parts.forEach { p ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Share ${p.label.lowercase()}") },
                    onClick = { open = false; ShareText.share(ctx, r, p) },
                )
            }
        }
    }
}

/**
 * The call's tag as one status row; tapping it opens the list. Picking one is a manual override that re-analysis
 * keeps; "Use AI tag" restores the analysed tag.
 */
@Composable
private fun TagRow(graph: AppGraph, r: RecordingEntity) {
    val scope = rememberCoroutineScope()
    val dao = graph.db.recordings()
    var open by remember { mutableStateOf(false) }
    val who = when {
        r.relationship == null -> ""
        r.relationshipManual -> " (set by you)"
        else -> " (set by AI)"
    }
    androidx.compose.foundation.layout.Box {
        StatusRow(
            if (r.relationship != null) Icons.AutoMirrored.Filled.Label else Icons.AutoMirrored.Outlined.OutlinedLabel,
            r.relationship?.let { "Tag: ${it.en}$who" } ?: "Tag: none yet (tap to choose)",
            highlight = r.relationship != null,
            onClick = { open = true },
        )
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Relationship.entries.forEach { t ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(t.en + if (r.relationship == t) "  ✓" else "") },
                    onClick = { open = false; scope.launch { dao.setRelationship(r.id, t.name, manual = true) } },
                )
            }
            if (r.relationshipManual) androidx.compose.material3.DropdownMenuItem(
                text = { Text(if (r.analysisJson != null) "Use AI tag" else "Clear (let AI tag it)") },
                onClick = {
                    open = false
                    val ai = AnalysisPrompt.relationshipFrom(r.analysisJson)
                    scope.launch { dao.setRelationship(r.id, ai?.name, manual = false) }
                },
            )
        }
    }
}

private val segJson = Json { ignoreUnknownKeys = true }

@Composable
private fun TranscriptCard(r: RecordingEntity) {
    val segments = remember(r.transcriptJson) {
        r.transcriptJson?.let { runCatching { segJson.decodeFromString(ListSerializer(Segment.serializer()), it) }.getOrNull() }.orEmpty()
    }
    Card {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            SelectionContainer {
                Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("תמלול", fontWeight = FontWeight.Bold)
                    if (segments.isEmpty()) Text(r.transcriptText.orEmpty())
                    val speakers = segments.mapNotNull { it.speaker }.distinct()
                    var last: String? = null
                    segments.forEach { seg ->
                        val t = seg.start.toInt()
                        val time = "${t / 60}:${"%02d".format(t % 60)}"
                        if (seg.speaker != null && seg.speaker != last) {
                            Text("דובר ${speakers.indexOf(seg.speaker) + 1} · $time", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
                            last = seg.speaker
                        }
                        Text(seg.text.trim())
                    }
                }
            }
        }
    }
}

@Composable
private fun CostCard(r: RecordingEntity) {
    if (r.transcriptionCostUsd == null && r.analysisCostUsd == null) return
    Column {
        Heading("Cost: ${Fmt.usd(r.totalCostUsd)}")
        val parts = listOfNotNull(
            r.transcriptionCostUsd?.let { "transcription ${Fmt.usd(it)} (≈ ${"%.1f".format((r.transcriptionGpuMs ?: 0) / 1000.0)} s GPU, estimate)" },
            r.analysisCostUsd?.let { "summary ${Fmt.usd(it)} (${r.analysisInputTokens} in / ${r.analysisOutputTokens} out tokens)" },
        )
        Text(parts.joinToString(" · ").replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodySmall)
    }
}

/** Section heading of the call page. */
@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

@Composable
private fun CallerRules(graph: AppGraph, r: RecordingEntity, onPolicies: () -> Unit) {
    val scope = rememberCoroutineScope()
    val policies by graph.db.policies().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val groups by produceState(ContactGroupIndex.EMPTY) { value = graph.contactGroups.index() }
    val resolution = PolicyResolver.explain(r, policies, groups)
    val effective = resolution.policy
    val own = policies.firstOrNull { PolicyResolver.matches(it, r.counterparty) }
    Column {
        Heading("Policy for this call")
        Text(resolution.reason { callerTypeTitle(it) }, style = MaterialTheme.typography.bodySmall)
        val days = { d: Int -> if (d < 0) "forever" else "$d days" }
        val what = (if (effective.transcribe) "transcribe" else "don't transcribe") +
            (if (effective.transcribe && effective.summarize) " + summarize" else "")
        val text = if (effective.textRetentionDays < 0) "" else ", text ${days(effective.textRetentionDays)}"
        Text(
            "$what · recording on phone ${days(effective.audioRetentionDays)}$text · cloud ${cloudLabel(effective).lowercase()}",
            style = MaterialTheme.typography.bodySmall,
        )
        if (r.keptForever()) Text("Marked keep forever: never deleted, whatever the policy says.", style = MaterialTheme.typography.bodySmall)
        val cp = r.counterparty
        // Text buttons without side padding, so they line up with the text above.
        val flat = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            if (cp != null) {
                TextButton(contentPadding = flat, onClick = { scope.launch { setCallerPolicy(graph, cp, own, effective, true) } }) { Text("Always process") }
                TextButton(contentPadding = flat, onClick = { scope.launch { setCallerPolicy(graph, cp, own, effective, false) } }) { Text("Never process") }
            }
            TextButton(contentPadding = flat, onClick = onPolicies) { Text("Edit policies…") }
        }
    }
}

private suspend fun setCallerPolicy(graph: AppGraph, counterparty: String, own: PolicyEntity?, base: PolicyEntity, process: Boolean) {
    if (own != null) {
        graph.db.policies().update(own.copy(transcribe = process, summarize = process))
    } else {
        graph.db.policies().insert(
            base.copy(
                id = 0, callerType = null, tag = null, contactGroup = null, priority = 0, displayName = counterparty,
                numbers = PhoneNumbers.normalize(counterparty).orEmpty(), transcribe = process, summarize = process,
            )
        )
    }
}

/** "Backed up to Google Drive · date", or that it waits for the next backup. Nothing when backup is off. */
@Composable
private fun BackupMark(graph: AppGraph, rec: RecordingEntity) {
    val backup by graph.drive.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val b = backup ?: return
    if (!b.enabled) return
    val done = androidx.compose.runtime.remember(rec) { app.callscribe.backup.BackupFormat.isBackedUp(rec) }
    StatusRow(
        if (done) Icons.Default.CloudDone else Icons.Default.CloudQueue,
        if (done) "Backed up to Google Drive" + (rec.backedUpAt?.let { " · " + Fmt.time(it / 1000) } ?: "")
        else "Not on Google Drive yet: goes up with the next backup" + if (b.wifiOnly) " (on Wi-Fi)" else "",
        highlight = done,
    )
}

/** One status line of the call page: icon + short text, the whole row tappable when [onClick] is set. */
@Composable
private fun StatusRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, highlight: Boolean, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Removes a call from CallScribe after its audio was trashed: stops any work on it and queues its Drive copies for removal. */
suspend fun removeCall(ctx: android.content.Context, graph: AppGraph, r: RecordingEntity) {
    androidx.work.WorkManager.getInstance(ctx).cancelUniqueWork("process-${r.id}")
    graph.drive.markDeleted(r.contentHash)
    graph.db.recordings().deleteById(r.id)
    app.callscribe.Logx.i("CallDetail", "call ${r.id} deleted by the user")
}

/** Manual "process": transcribe (if needed) and summarize when an AI provider is set up. Used by the list and detail screens. */
suspend fun processNow(ctx: android.content.Context, graph: AppGraph, r: RecordingEntity) {
    val s = graph.settings.get()
    val steps = buildSet {
        add(ProcessWorker.STEP_TRANSCRIBE)
        if (graph.providers.analyzer(s)?.isConfigured() == true) add(ProcessWorker.STEP_ANALYZE)
    }
    graph.db.recordings().setStatus(r.id, Status.QUEUED)
    WorkScheduler.enqueueProcess(ctx, r.id, steps, force = true, onDevice = graph.providers.isOnDevice(s))
}

@Composable
private fun AudioPlayer(uri: String) {
    val ctx = LocalContext.current
    val player = remember(uri) { runCatching { MediaPlayer.create(ctx, Uri.parse(uri)) }.getOrNull() }
    var playing by remember { mutableStateOf(false) }
    var pos by remember { mutableFloatStateOf(0f) }
    DisposableEffect(player) { onDispose { player?.release() } }
    if (player == null) return
    LaunchedEffect(playing) {
        while (playing) {
            pos = player.currentPosition.toFloat() / player.duration.coerceAtLeast(1)
            if (!player.isPlaying) playing = false
            delay(250)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = {
            if (player.isPlaying) { player.pause(); playing = false } else { player.start(); playing = true }
        }) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play") }
        Slider(value = pos, onValueChange = { pos = it; player.seekTo((it * player.duration).toInt()) }, modifier = Modifier.weight(1f))
    }
}
