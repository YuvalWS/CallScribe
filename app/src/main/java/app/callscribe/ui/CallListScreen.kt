package app.callscribe.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.callscribe.AppGraph
import app.callscribe.data.LabelKind
import app.callscribe.data.RecordingEntity
import app.callscribe.data.Relationship
import app.callscribe.data.Status
import app.callscribe.detect.WorkScheduler
import kotlinx.coroutines.launch

private enum class Filter(val title: String, val test: (RecordingEntity) -> Boolean) {
    ALL("All", { true }),
    SPAM("Spam / fraud", { it.labelKind == LabelKind.SPAM || it.labelKind == LabelKind.FRAUD || it.verdict == "spam" }),
    UNKNOWN("Unknown", { it.labelKind == LabelKind.UNKNOWN_NUMBER || it.labelKind == LabelKind.PRIVATE || it.labelKind == LabelKind.CALLER_ID }),
    CONTACTS("Contacts", { it.labelKind == LabelKind.CONTACT }),
    TODO("Not transcribed", { it.transcriptText == null }),
}

/** Matches name, number (any format), transcript / summary text and tag names. Pure — unit-tested. */
object CallSearch {
    fun matches(r: RecordingEntity, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        val lower = q.lowercase()
        val fields = listOfNotNull(r.counterparty, r.samsungLabel, r.displayName, r.transcriptText, r.summary, r.callerIntent)
        if (fields.any { it.lowercase().contains(lower) }) return true
        if (r.relationship != null && r.relationship in Relationship.matching(lower)) return true
        val digits = q.filter { it.isDigit() }
        if (digits.length >= 3 && q.all { it.isDigit() || it in "+-() " }) {
            val mine = r.counterparty?.filter { it.isDigit() } ?: return false
            // "0541234567" should find "+972541234567": compare without the leading 0 / country code.
            val needle = digits.trimStart('0')
            return mine.contains(digits) || (needle.length >= 3 && mine.contains(needle))
        }
        return false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallListScreen(graph: AppGraph, onOpen: (Long) -> Unit, onSettings: () -> Unit, onSetup: () -> Unit, onFinishSetup: (SetupStep) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val rows by graph.db.recordings().observeAll().collectAsStateWithLifecycle(initialValue = null)
    val settings by graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var dateSel by rememberSaveable { mutableStateOf("") }
    var tag by rememberSaveable { mutableStateOf<Relationship?>(null) }
    val setup = rememberSetupStatus(graph)
    // Selection mode (bulk processing or deleting): null = off.
    var selected by remember { mutableStateOf<Set<Long>?>(null) }
    var confirm by remember { mutableStateOf<List<RecordingEntity>?>(null) }
    BackHandler(enabled = selected != null) { selected = null }
    var askDelete by remember { mutableStateOf<List<RecordingEntity>?>(null) }
    var trashing by remember { mutableStateOf<List<RecordingEntity>?>(null) }
    // One Android confirmation moves all the selected recordings to the trash; only then are the calls removed.
    val trash = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { res ->
        val list = trashing ?: return@rememberLauncherForActivityResult
        trashing = null
        if (res.resultCode == android.app.Activity.RESULT_OK) scope.launch { list.forEach { removeCall(ctx, graph, it) }; selected = null }
    }
    var shownIds by remember { mutableStateOf<List<Long>>(emptyList()) }

    Scaffold(topBar = {
        val sel = selected
        if (sel == null) TopAppBar(
            title = { Text("CallScribe") },
            actions = {
                IconButton(onClick = { WorkScheduler.scanNow(ctx) }) { Icon(Icons.Default.Refresh, "Rescan") }
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
            },
        ) else TopAppBar(
            title = { Text("${sel.size} selected") },
            navigationIcon = { IconButton(onClick = { selected = null }) { Icon(Icons.Default.Close, "Stop selecting") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            actions = {
                val allOn = shownIds.isNotEmpty() && sel.containsAll(shownIds)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(allOn, onCheckedChange = { selected = if (allOn) sel - shownIds.toSet() else sel + shownIds })
                    Text("All", style = MaterialTheme.typography.labelLarge)
                }
                IconButton(enabled = sel.isNotEmpty(), onClick = { askDelete = rows.orEmpty().filter { it.id in sel } }) {
                    Icon(Icons.Default.Delete, "Delete selected calls")
                }
                TextButton(enabled = sel.isNotEmpty(), onClick = {
                    val ready = settings?.let { graph.providers.transcriber(it)?.isConfigured() } == true
                    if (!ready) onSetup() else confirm = rows.orEmpty().filter { it.id in sel }
                }) { Text("Process") }
            },
        )
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val all = rows.orEmpty()
            val processed = remember(all) { all.count { it.transcriptText != null } }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Search calls", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    Row {
                        if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear, "Clear search") }
                        DateFilterChip(dateSel, iconOnly = true) { dateSel = it }
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            )
            val dateRange = remember(dateSel) { DateSelection.resolve(dateSel, java.time.LocalDate.now()) }
            val shown = remember(all, filter, query, dateRange, tag) {
                all.filter {
                    filter.test(it) && (tag == null || it.relationship == tag) &&
                        CallSearch.matches(it, query) && (dateRange?.contains(it.callTimeSec) ?: true)
                }
            }
            shownIds = remember(shown) { shown.map { it.id } }
            Text(
                (if (shown.size != all.size) "showing ${shown.size} of ${all.size}" else "${all.size} recordings") +
                    " · $processed transcribed",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            val st = settings
            val missing = setup?.missingRequired().orEmpty()
            if (st != null && st.onboardingDone && !st.setupBannerDismissed && missing.isNotEmpty()) {
                SetupBanner(
                    missing,
                    onFinish = { setup?.firstIncompleteRequired()?.let(onFinishSetup) },
                    onDismiss = { scope.launch { graph.settings.update { it.copy(setupBannerDismissed = true) } } },
                )
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (dateSel.isNotEmpty()) DateFilterChip(dateSel) { dateSel = it } // the chosen range, first, with ✕
                Filter.entries.forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.title) })
                }
                // Tags share the same row: one line of filters instead of two.
                Relationship.entries.forEach { t ->
                    FilterChip(selected = tag == t, onClick = { tag = if (tag == t) null else t }, label = { Text(t.en) })
                }
            }
            BulkBanner(graph, all)
            if (selected != null) Text(
                "Tap more calls to add them, or All for every call matching the search and filters.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (rows == null) return@Column
            if (shown.isEmpty()) {
                Text(
                    when {
                        all.isEmpty() -> "No call recordings found yet. Turn on call recording in the Phone app, then tap Rescan."
                        query.isNotBlank() && dateRange == null && tag == null -> "No calls match \"$query\"."
                        dateRange != null || tag != null -> "No calls match the current search and filters."
                        else -> "Nothing here."
                    },
                    modifier = Modifier.padding(24.dp),
                )
            }
            val ready = settings?.let { graph.providers.transcriber(it)?.isConfigured() } == true
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.id }) { r ->
                    val sel = selected
                    CallRow(
                        r,
                        selected = sel?.contains(r.id),
                        onClick = { if (sel != null) selected = if (r.id in sel) sel - r.id else sel + r.id else onOpen(r.id) },
                        onLongClick = { selected = (sel ?: emptySet()) + r.id },
                        onProcess = { if (ready) scope.launch { processNow(ctx, graph, r) } else onSetup() },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
    askDelete?.let { list ->
        val kept = list.count { it.keepForever }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askDelete = null },
            title = { Text(if (list.size == 1) "Delete this call?" else "Delete ${list.size} calls?") },
            text = {
                Text(
                    "The recordings move to the phone's trash (you can restore them from there for 30 days). Their transcripts " +
                        "and summaries are deleted from CallScribe, and their Google Drive backup copies at the next backup." +
                        when (kept) { 0 -> ""; 1 -> " One of them is marked Keep forever."; else -> " $kept of them are marked Keep forever." },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = null
                    val withAudio = list.filter { !it.fileMissing && it.uri.isNotBlank() }
                    if (withAudio.isEmpty()) {
                        scope.launch { list.forEach { removeCall(ctx, graph, it) }; selected = null }
                    } else runCatching {
                        val pi = android.provider.MediaStore.createTrashRequest(
                            ctx.contentResolver, withAudio.map { android.net.Uri.parse(it.uri) }, true,
                        )
                        trashing = list
                        trash.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
                    }.onFailure {
                        trashing = null
                        app.callscribe.Logx.w("CallList", "bulk delete", it)
                        android.widget.Toast.makeText(ctx, "Couldn't delete: ${it.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { askDelete = null }) { Text("Cancel") } },
        )
    }
    confirm?.let { rowsToProcess ->
        BulkConfirmDialog(graph, rowsToProcess, onDismiss = { confirm = null }, onStarted = { confirm = null; selected = null })
    }
}

/**
 * One call, kept quiet: name + time, then length · tag (· status while busy or failed), then one line of summary.
 * Only calls flagged as spam get an icon; costs live in the call's own screen. [selected] null = not selecting.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CallRow(
    r: RecordingEntity, selected: Boolean?, onClick: () -> Unit, onLongClick: () -> Unit, onProcess: () -> Unit,
) {
    val busy = r.status in setOf(Status.QUEUED, Status.TRANSCRIBING, Status.ANALYZING)
    val flagged = r.verdict == "spam" || (r.verdict == null && (r.labelKind == LabelKind.SPAM || r.labelKind == LabelKind.FRAUD))
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)
        .padding(start = if (selected != null) 4.dp else 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (selected != null) Checkbox(selected, onCheckedChange = { onClick() })
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (flagged) Icon(
                    Icons.Default.Report, "Spam", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error,
                )
                if (r.keepForever) Icon(Icons.Default.Bookmark, "Kept forever", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    Fmt.title(r), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Text(Fmt.time(r.callTimeSec), style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(Fmt.duration(r.durationMs), style = MaterialTheme.typography.bodySmall)
                r.relationship?.let { TagPill(it.en, relationshipColor(it) ?: MaterialTheme.colorScheme.surfaceVariant) }
                when {
                    busy || r.status == Status.FAILED -> Text(
                        Fmt.status(r.status), style = MaterialTheme.typography.bodySmall,
                        color = if (r.status == Status.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    r.fileMissing -> Text("audio deleted", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
            val line = r.callerIntent ?: r.summary ?: r.transcriptText
            // Left-aligned like the rest of the row, also when the text is Hebrew.
            // One line: a line break would cut the preview short.
            if (line != null) Text(
                line.replace(Regex("""\s+"""), " ").trim(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (selected != null) return@Row // row actions are hidden while selecting
        // One fixed-width slot, so the times line up whether or not a row has an action.
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            when {
                busy -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                r.transcriptText == null && !r.fileMissing ->
                    IconButton(onClick = onProcess, modifier = Modifier.semantics { contentDescription = "Transcribe ${Fmt.title(r)}" }) {
                        Icon(Icons.Default.Subtitles, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
            }
        }
    }
}

/** A small one-line colored label (lighter than a chip, never wraps). */
@Composable
private fun TagPill(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium,
        color = androidx.compose.ui.graphics.Color(0xFF1C1B1F),
        modifier = Modifier.background(color, androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

