package app.callscribe.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.callscribe.pipeline.NoteChannel

/**
 * Notification settings, read live from Android each time the screen shows: Android owns them (apps can't switch a
 * channel back on or change its sound), so each row opens Android's page for that kind and the state shown here
 * is always the real one.
 */
@Composable
fun NotificationsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { refresh++; onPauseOrDispose { } }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    Page("Notifications", onBack) {
        if (refresh < 0) return@Page // reading it re-reads Android's state on every resume
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val allowed = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            nm.areNotificationsEnabled()
        Text(
            "Android keeps these settings. This screen shows them as they are and opens Android's page for each kind, " +
                "so it is always in step with the phone's settings.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (!allowed) {
            Text("Notifications are off for CallScribe.", color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else ctx.openSettings(appNotificationSettings(ctx))
            }) { Text("Turn on notifications") }
        }
        HorizontalDivider()
        NoteChannel.entries.forEach { ch ->
            ch.create(ctx) // make sure Android knows it, so its page opens
            val importance = nm.getNotificationChannel(ch.id)?.importance ?: NotificationManager.IMPORTANCE_NONE
            Row(
                Modifier.fillMaxWidth().clickable {
                    ctx.openSettings(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, ch.id),
                    )
                }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(ch.title, style = MaterialTheme.typography.titleMedium)
                    Text(ch.detail, style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (!allowed) "Off (all CallScribe notifications are off)" else importanceText(importance),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!allowed || importance == NotificationManager.IMPORTANCE_NONE) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary,
                    )
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Change in Android settings")
            }
        }
        HorizontalDivider()
        OutlinedButton(onClick = { ctx.openSettings(appNotificationSettings(ctx)) }) { Text("All notification settings") }
    }
}

private fun importanceText(i: Int) = when (i) {
    NotificationManager.IMPORTANCE_NONE -> "Off"
    NotificationManager.IMPORTANCE_MIN -> "On · silent, minimized"
    NotificationManager.IMPORTANCE_LOW -> "On · silent"
    NotificationManager.IMPORTANCE_HIGH, NotificationManager.IMPORTANCE_MAX -> "On · sound and pop-up"
    else -> "On · sound"
}

private fun appNotificationSettings(ctx: Context) =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)

private fun Context.openSettings(intent: Intent) {
    runCatching { startActivity(intent) }
}
