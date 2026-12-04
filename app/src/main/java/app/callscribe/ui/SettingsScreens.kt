package app.callscribe.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.callscribe.AppGraph
import app.callscribe.data.AppSettings
import app.callscribe.data.SecretStore
import app.callscribe.detect.WorkScheduler
import app.callscribe.rules.PhoneNumbers
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Page(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(title) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
    }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
internal fun Section(title: String) = Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

@Composable
fun SettingsScreen(
    graph: AppGraph, onBack: () -> Unit, onProviders: () -> Unit, onRules: () -> Unit, onRetention: () -> Unit,
    onRunSetup: () -> Unit, onBackup: () -> Unit, onLog: () -> Unit, onNotifications: () -> Unit,
    onAdvanced: () -> Unit,
) {
    val s by graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    Page("Settings", onBack) {
        val st = s ?: return@Page
        val setupStatus = rememberSetupStatus(graph)
        var dismissed by remember { mutableStateOf(RecommendationPrefs.dismissed(ctx)) }
        setupStatus?.recommendations()?.filter { it !in dismissed }?.takeIf { it.isNotEmpty() }?.let { list ->
            Recommendations(list) { r -> RecommendationPrefs.dismiss(ctx, r); dismissed = RecommendationPrefs.dismissed(ctx) }
        }
        NavRow("Transcription & AI providers", "Your RunPod endpoint and your AI provider (Gemini, OpenRouter, Claude)", onProviders)
        NavRow("Processing & retention policies", "Per caller type or contact: transcribe, summarize, how long to keep", onRules)
        NavRow("Retention review", "Recordings past their retention period", onRetention)
        NavRow("Google Drive backup", "Transcripts, policies and optionally recordings in your own Drive", onBackup)
        NavRow("Notifications", "Call results, spam calls, problems: what alerts you and how", onNotifications)
        NavRow("Advanced", "Recordings folder, export to your own server (webhook)", onAdvanced)
        NavRow("Run setup again", "Permissions, call recording, background, providers and starting policy", onRunSetup)
        HorizontalDivider()

        Section("Background")
        Text(
            "Two separate settings keep automatic processing on time. Both are recommended.",
            style = MaterialTheme.typography.bodySmall,
        )
        val unrestricted = setupStatus?.batteryUnrestricted == true
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                if (unrestricted) androidx.compose.material.icons.Icons.Default.CheckCircle else androidx.compose.material.icons.Icons.Default.Warning,
                if (unrestricted) "Done" else "Not done", Modifier.padding(top = 2.dp),
                tint = if (unrestricted) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color(0xFFE6A100),
            )
            Text(if (unrestricted) "Battery: Unrestricted" else "Battery: Optimized (not done)", style = MaterialTheme.typography.titleSmall)
        }
        Text("Android's battery setting for this app: App info → Battery → Unrestricted.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", ctx.packageName, null))) }
        }) { Text("Open app info") }
        Text("Never sleeping apps (Samsung)", style = MaterialTheme.typography.titleSmall)
        Text(
            "Samsung's own list: Settings → Battery → Background usage limits → Never sleeping apps → add CallScribe. " +
                "Android doesn't let apps check this one, so it has no status.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }) { Text("Open battery settings") }
        HorizontalDivider()

        Troubleshooting(onLog)
    }
}

/** Settings few people need: where recordings are, and the webhook export. */
@Composable
fun AdvancedSettingsScreen(graph: AppGraph, onBack: () -> Unit) {
    val s by graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    Page("Advanced", onBack) {
        val st = s ?: return@Page
        Section("Recordings folder")
        var prefixes by remember { mutableStateOf(st.pathPrefixes.joinToString(", ")) }
        OutlinedTextField(prefixes, { prefixes = it }, label = { Text("Folders (comma separated)") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                scope.launch {
                    graph.settings.update { it.copy(pathPrefixes = prefixes.split(',').map { p -> p.trim() }.filter { p -> p.isNotEmpty() }) }
                    WorkScheduler.scanNow(ctx)
                }
            }) { Text("Save & rescan") }
            OutlinedButton(onClick = { scope.launch { graph.db.recordings().deleteMissing() } }) { Text("Remove entries without audio") }
        }
        HorizontalDivider()

        Section("Export (webhook)")
        Text("Optional: also upload recordings to your own server, e.g. a Home Assistant webhook.", style = MaterialTheme.typography.bodySmall)
        var url by remember { mutableStateOf(st.webhookUrl) }
        var token by remember { mutableStateOf("") }
        OutlinedTextField(url, { url = it }, label = { Text("Webhook URL") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(
            token, { token = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Bearer token (optional)") },
            placeholder = { Text(graph.secrets.masked(SecretStore.Key.WEBHOOK_TOKEN) ?: "") },
            visualTransformation = PasswordVisualTransformation(),
        )
        SwitchRow("Export automatically processed calls", st.autoExport) { v -> scope.launch { graph.settings.update { it.copy(autoExport = v) } } }
        Button(onClick = {
            scope.launch {
                graph.settings.update { it.copy(webhookUrl = url.trim()) }
                if (token.isNotBlank()) graph.secrets.set(SecretStore.Key.WEBHOOK_TOKEN, token)
                token = ""
            }
        }) { Text("Save") }
    }
}

/** Recommendations the user closed with ✕: never shown again. */
object RecommendationPrefs {
    private fun prefs(ctx: android.content.Context) = ctx.getSharedPreferences("recommendations", android.content.Context.MODE_PRIVATE)
    fun dismissed(ctx: android.content.Context): Set<Recommendation> =
        prefs(ctx).getStringSet("dismissed", emptySet()).orEmpty().mapNotNull { n -> Recommendation.entries.firstOrNull { it.name == n } }.toSet()
    fun dismiss(ctx: android.content.Context, r: Recommendation) =
        prefs(ctx).edit().putStringSet("dismissed", dismissed(ctx).map { it.name }.toSet() + r.name).apply()
}

/** Skipped setup items that still matter, each with a button that fixes it and ✕ to hide it for good. */
@Composable
private fun Recommendations(items: List<Recommendation>, onDismiss: (Recommendation) -> Unit) {
    val ctx = LocalContext.current
    // A granted contacts permission re-checks named calls at once (the scan does it).
    val askContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) WorkScheduler.scanNow(ctx) }
    androidx.compose.material3.Card(
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Recommended", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            items.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onDismiss(r) }) { Icon(androidx.compose.material.icons.Icons.Default.Close, "Don't show again") }
                }
                Text(r.detail, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    val intent = when (r) {
                        Recommendation.BATTERY -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", ctx.packageName, null))
                        Recommendation.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                        Recommendation.CONTACTS -> { askContacts.launch(android.Manifest.permission.READ_CONTACTS); return@OutlinedButton }
                    }
                    runCatching { ctx.startActivity(intent) }
                }) {
                    Text(when (r) { Recommendation.BATTERY -> "Open app info"; Recommendation.NOTIFICATIONS -> "Open notification settings"; Recommendation.CONTACTS -> "Allow contacts" })
                }
            }
        }
    }
}

/** Logging controls: detailed logs on/off at runtime, and sharing the log file. */
@Composable
private fun Troubleshooting(onLog: () -> Unit) {
    val ctx = LocalContext.current
    var detailed by remember { mutableStateOf(app.callscribe.Logx.detailed) }
    Section("Troubleshooting")
    Text(
        "CallScribe keeps a short log on the phone (no names, numbers, transcripts or keys) that you can share when " +
            "something goes wrong. Errors and important events are always logged; detailed logs add every step.",
        style = MaterialTheme.typography.bodySmall,
    )
    SwitchRow("Detailed logs", detailed) { v -> app.callscribe.Logx.setDetailed(v); detailed = app.callscribe.Logx.detailed }
    Text(
        "Over USB you can also switch them on with: adb shell setprop log.tag.CallScribe DEBUG",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onLog) { Text("View log") }
        OutlinedButton(onClick = { LogView.share(ctx) }) { Text("Share log") }
        OutlinedButton(onClick = { app.callscribe.Logx.clear() }) { Text("Clear") }
    }
}

@Composable
internal fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}

@Composable
internal fun CheckRow(text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled) { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange, enabled = enabled)
        Text(text)
    }
}
