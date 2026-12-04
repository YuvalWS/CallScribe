package app.callscribe.detect

import app.callscribe.Logx
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.callscribe.CallScribeApp
import app.callscribe.data.RecordingEntity
import app.callscribe.data.Status
import app.callscribe.pipeline.ProcessWorker
import app.callscribe.rules.ContactGroupIndex
import app.callscribe.rules.PolicyResolver
import java.time.Duration
import java.util.concurrent.TimeUnit

object WorkScheduler {
    private const val TRIGGER = "scan-trigger"
    private const val PERIODIC = "scan-periodic"

    fun armAll(context: Context) {
        armTrigger(context)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ScanWorker>(15, TimeUnit.MINUTES).build(),
        )
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "retention-daily", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<app.callscribe.pipeline.RetentionWorker>(1, TimeUnit.DAYS).build(),
        )
    }

    /** Content-URI trigger fires once per change batch; ScanWorker re-arms it every run. */
    fun armTrigger(context: Context) {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(Duration.ofSeconds(5))
            .setTriggerContentMaxDelay(Duration.ofSeconds(30))
            .build()
        val req = OneTimeWorkRequestBuilder<ScanWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(ScanWorker.KEY_FROM_TRIGGER to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TRIGGER, ExistingWorkPolicy.REPLACE, req)
    }

    fun scanNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "scan-now", ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<ScanWorker>().build(),
        )
    }

    /**
     * [onDevice]: transcription runs on the phone, so the network is only needed for export/analysis.
     * [requireCharging]: wait for the charger (on-device automatic jobs, to spare the battery).
     */
    fun enqueueProcess(
        context: Context, recordingId: Long, steps: Set<String>, force: Boolean,
        onDevice: Boolean = false, requireCharging: Boolean = false,
    ) {
        val needsNetwork = !onDevice || ProcessWorker.STEP_EXPORT in steps || ProcessWorker.STEP_ANALYZE in steps
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
            .setRequiresCharging(requireCharging && onDevice && ProcessWorker.STEP_TRANSCRIBE in steps)
            .build()
        val req = OneTimeWorkRequestBuilder<ProcessWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
            .setInputData(
                workDataOf(
                    ProcessWorker.KEY_ID to recordingId,
                    ProcessWorker.KEY_STEPS to steps.joinToString(","),
                    ProcessWorker.KEY_FORCE to force,
                )
            )
            .build()
        val policy = if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork("process-$recordingId", policy, req)
    }
}

class ScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        const val KEY_FROM_TRIGGER = "from_trigger"
        private const val TAG = "ScanWorker"
    }

    override suspend fun doWork(): Result {
        val graph = (applicationContext as CallScribeApp).graph
        try {
            var settings = graph.settings.get()
            if (settings.autoProcessFromSec == 0L) {
                // First run: only calls recorded from now on are processed automatically.
                val now = System.currentTimeMillis() / 1000
                graph.settings.update { it.copy(autoProcessFromSec = now) }
                settings = graph.settings.get()
            }
            val files = graph.scanner.list(settings.pathPrefixes)
            val result = graph.syncFiles(files)
            Logx.i(TAG, "scan: ${files.size} files, ${result.newRows.size} new, ${result.relinked} relinked, ${result.missing} missing")

            graph.db.policies().ensureGroupDefaults()
            val policies = graph.db.policies().all()
            val newRows = checkNames(graph, result.newRows, policies)
            val groups = if (newRows.isEmpty()) ContactGroupIndex.EMPTY else graph.contactGroups.index()
            for (row in newRows) {
                if (row.dateAddedSec < settings.autoProcessFromSec) { Logx.d(TAG, "call ${row.id}: older than automatic start, left alone"); continue }
                handleNew(row, policies, groups, settings)
            }
            return Result.success()
        } catch (e: SecurityException) {
            Logx.w(TAG, "no media permission yet", e)
            return Result.success()
        } finally {
            if (inputData.getBoolean(KEY_FROM_TRIGGER, false)) WorkScheduler.armTrigger(applicationContext)
        }
    }

    /**
     * Checks named calls against the phone's contacts (see [CallerNames]) and stores the corrected kinds. A call
     * recorded earlier is left as it is when its new kind would put it under a policy that deletes it (its text or
     * audio, on the phone or on Drive) — a correction must never delete anything. Returns [newRows], corrected.
     */
    private suspend fun checkNames(
        graph: app.callscribe.AppGraph, newRows: List<RecordingEntity>, policies: List<app.callscribe.data.PolicyEntity>,
    ): List<RecordingEntity> {
        val names = graph.contactGroups.names() ?: return newRows
        val dao = graph.db.recordings()
        val rows = dao.all()
        val changes = CallerNames.changes(rows, names.keys)
        if (changes.isEmpty()) return newRows
        val newIds = newRows.map { it.id }.toSet()
        val groups = graph.contactGroups.index()
        val now = System.currentTimeMillis() / 1000
        fun due(list: List<RecordingEntity>): Set<Long> {
            val p = app.callscribe.rules.Retention.plan(list, policies, now, groups = groups)
            return (p.deleteText + p.trashAudio + p.cloudAudio + p.cloudText).map { it.id }.toSet()
        }
        val before = due(rows)
        val after = due(rows.map { r -> changes[r.id]?.let { r.copy(labelKind = it) } ?: r })
        val kept = after.filter { it !in before && it !in newIds && it in changes }.toSet()
        val applied = changes.filterKeys { it !in kept }
        for ((id, kind) in applied) dao.setLabelKind(id, kind.name)
        if (applied.isNotEmpty()) { // (calls kept as they were come back every scan: not logged again)
            // Which accounts the names called contacts come from (no names): shows if a phone keeps caller-ID names as contacts.
            val accounts = rows.filter { (applied[it.id] ?: it.labelKind) == app.callscribe.data.LabelKind.CONTACT }
                .flatMap { r -> names.accountsByKey[CallerNames.key(r.counterparty.orEmpty())].orEmpty() }
                .groupingBy { it }.eachCount()
            Logx.i(
                TAG,
                "contacts check: ${applied.count { it.value == app.callscribe.data.LabelKind.CALLER_ID }} calls are caller-ID names, " +
                    "${applied.count { it.value == app.callscribe.data.LabelKind.CONTACT }} are contacts again" +
                    (if (kept.isNotEmpty()) "; ${kept.size} older calls left as contacts so their policy doesn't delete them" else "") +
                    "; contact calls by account: $accounts",
            )
        }
        return newRows.map { r -> applied[r.id]?.let { r.copy(labelKind = it) } ?: r }
    }

    private suspend fun handleNew(
        row: RecordingEntity,
        policies: List<app.callscribe.data.PolicyEntity>,
        groups: ContactGroupIndex,
        settings: app.callscribe.data.AppSettings,
    ) {
        val graph = (applicationContext as CallScribeApp).graph
        val policy = PolicyResolver.forProcessing(row, policies, groups)
        val canTranscribe = graph.providers.transcriber(settings)?.isConfigured() == true
        Logx.d(TAG, "call ${row.id}: new, type ${row.labelKind}, auto=${settings.autoEnabled} transcribe=${policy.transcribe} summarize=${policy.summarize} provider ready=$canTranscribe")
        if (!settings.autoEnabled || !policy.transcribe || app.callscribe.pipeline.BulkPlan.tooShort(row)) {
            graph.db.recordings().setStatus(row.id, Status.SKIPPED_BY_RULE)
            return
        }
        val steps = buildSet {
            if (settings.autoExport && settings.webhookUrl.isNotBlank()) add(ProcessWorker.STEP_EXPORT)
            if (canTranscribe) {
                add(ProcessWorker.STEP_TRANSCRIBE)
                if (policy.summarize) add(ProcessWorker.STEP_ANALYZE)
            }
        }
        if (steps.isEmpty()) return
        Logx.i(TAG, "call ${row.id}: queued automatically, steps $steps")
        graph.db.recordings().setStatus(row.id, Status.QUEUED)
        val onDevice = graph.providers.isOnDevice(settings)
        WorkScheduler.enqueueProcess(
            applicationContext, row.id, steps, force = false,
            onDevice = onDevice, requireCharging = settings.onDeviceOnlyWhileCharging,
        )
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WorkScheduler.armAll(context)
    }
}
