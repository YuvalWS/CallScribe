package app.callscribe.pipeline

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.callscribe.R
import app.callscribe.data.RecordingEntity
import app.callscribe.data.Status
import app.callscribe.ui.MainActivity

/**
 * CallScribe's notification channels. Android owns each channel's settings (on/off, sound, pop-up); the app's
 * Notifications screen shows them live from Android and opens Android's page for one, so the two never disagree.
 * Ids are permanent: changing one loses the user's settings for it.
 */
enum class NoteChannel(val id: String, val title: String, val detail: String, val importance: Int) {
    RESULTS("calls", "Call results", "A call was transcribed and summarized", NotificationManager.IMPORTANCE_DEFAULT),
    SPAM("spam", "Spam calls", "A call looked like spam or fraud", NotificationManager.IMPORTANCE_DEFAULT),
    ALERTS("alerts", "Problems & reminders", "A call failed, a provider or Drive needs you, recordings are past retention", NotificationManager.IMPORTANCE_DEFAULT),
    PROGRESS("progress", "Transcription progress", "While a call is transcribed on the phone", NotificationManager.IMPORTANCE_LOW),
    BULK("bulk", "Bulk processing", "While several calls are processed together", NotificationManager.IMPORTANCE_LOW),
    ;

    fun create(context: Context) = context.getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(id, title, importance).apply { description = detail })
}

class Notifier(private val context: Context) {
    companion object {
        const val CHANNEL = "calls"
        private val ALERTS = NoteChannel.ALERTS.id
        const val EXTRA_RECORDING_ID = "recording_id"
        const val EXTRA_OPEN_RETENTION = "open_retention"
        const val EXTRA_OPEN_BACKUP = "open_backup"
        const val EXTRA_OPEN_PROVIDERS = "open_providers"
    }

    fun createChannel() = NoteChannel.entries.forEach { it.create(context) }

    fun notifyRetention(count: Int, bytes: Long) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_OPEN_RETENTION, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(context, -2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, ALERTS)
            .setSmallIcon(R.drawable.ic_stat_callscribe)
            .setContentTitle("$count recordings past their retention period")
            .setContentText("%.1f MB can be moved to the trash. Tap to review.".format(bytes / 1e6))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(-2, n)
    }

    /** A connection check finished with an error after the user left the Providers screen. */
    fun notifyConnectionFailed(provider: String, message: String) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_OPEN_PROVIDERS, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(context, -5, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, ALERTS)
            .setSmallIcon(R.drawable.ic_stat_callscribe)
            .setContentTitle("$provider connection failed")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(-5, n)
    }

    fun notifyBackupSignIn() {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_OPEN_BACKUP, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(context, -3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, ALERTS)
            .setSmallIcon(R.drawable.ic_stat_callscribe)
            .setContentTitle("Google Drive backup paused")
            .setContentText("Google needs you to sign in again. Tap to reconnect.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(-3, n)
    }

    fun notifyResult(r: RecordingEntity) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val who = r.counterparty ?: r.samsungLabel ?: "Unknown caller"
        val (title, text) = when {
            r.status == Status.FAILED -> "⚠ $who" to (r.error ?: "Processing failed")
            r.verdict != null -> {
                val pct = ((r.spamConfidence ?: 0.0) * 100).toInt()
                val head = when (r.verdict) {
                    "spam" -> "🚫 ספאם ($pct%)"
                    "not_spam" -> "📞"
                    else -> "❔"
                }
                "$head · $who" to (r.callerIntent?.ifBlank { null } ?: r.summary ?: "")
            }
            r.transcriptText != null -> "📝 $who" to r.transcriptText.take(200)
            else -> return
        }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_RECORDING_ID, r.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(context, r.id.toInt(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val channel = when {
            r.status == Status.FAILED -> ALERTS
            r.verdict == "spam" -> NoteChannel.SPAM.id
            else -> CHANNEL
        }
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_callscribe)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(text, r.summary?.takeIf { it != text }).joinToString("\n\n")))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(r.id.toInt(), n)
    }
}
