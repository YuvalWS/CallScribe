package app.callscribe.pipeline

import app.callscribe.Logx
import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.callscribe.CallScribeApp
import app.callscribe.data.RecordingEntity
import app.callscribe.data.Relationship
import app.callscribe.data.SecretStore
import app.callscribe.data.Status
import app.callscribe.providers.AudioInput
import app.callscribe.providers.CallMeta
import app.callscribe.providers.ProviderError
import app.callscribe.providers.Segment
import app.callscribe.providers.SpeakerTranscript
import app.callscribe.providers.TranscriptionState
import app.callscribe.providers.ondevice.LocalTranscriber
import app.callscribe.providers.ondevice.SegmentAssembler
import androidx.work.WorkInfo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Processes one recording: optional webhook export → transcription → analysis.
 * Used for both automatic (rules) and manual (button) processing.
 */
class ProcessWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        const val KEY_ID = "id"
        const val KEY_STEPS = "steps"
        const val KEY_FORCE = "force"
        /** Part of a bulk run: never fails the lane, no per-call notification, honours cancel and the spending cap. */
        const val KEY_BULK = "bulk"
        const val STEP_EXPORT = "export"
        const val STEP_TRANSCRIBE = "transcribe"
        const val STEP_ANALYZE = "analyze"
        private const val TAG = "ProcessWorker"
        /** Retries for "still waiting" / temporary provider errors (each attempt polls for up to [POLL_MS]). */
        /**
         * Runs of one request. While Android sees no network at all a run doesn't start (the work waits for a
         * connection without using runs); these are for a server error, or a network that's up but not getting
         * through. With the 30 s doubling backoff, 6 runs span ~15 minutes.
         */
        private const val MAX_ATTEMPTS = 6
        /** Paid uploads per request at most, however many retries happen: retries normally resume the same job. */
        const val MAX_SUBMITS = 2
        /** How long one attempt waits for the server: under Android's 10-minute limit for a background job. */
        private const val POLL_MS = 8 * 60_000L
        private val segJson = Json { ignoreUnknownKeys = true }
    }

    private val graph get() = (applicationContext as CallScribeApp).graph
    private val dao get() = graph.db.recordings()

    override suspend fun doWork(): Result {
        val res = work()
        if (res !is Result.Retry) {
            submitCounts().edit().remove(this.id.toString()).apply()
            progress().edit().remove(this.id.toString()).apply()
        }
        return res
    }

    private suspend fun work(): Result {
        val id = inputData.getLong(KEY_ID, -1)
        val steps = inputData.getString(KEY_STEPS).orEmpty().split(',').filter { it.isNotBlank() }.toSet()
        val force = inputData.getBoolean(KEY_FORCE, false)
        val bulk = inputData.getBoolean(KEY_BULK, false)
        Logx.i(TAG, "call $id: start steps=$steps bulk=$bulk attempt=$runAttemptCount network=${networkState()}")
        if (!bulk) return run(id, steps, force, bulk = false)
        val row = dao.get(id) ?: return Result.success()
        if (!graph.bulk.mayProceed(row)) { Logx.i(TAG, "call $id: skipped (bulk run stopped)"); return Result.success() }
        val res = try { run(id, steps, force, bulk = true) } finally { graph.bulk.updateNotification() }
        // A failed call is recorded on the call; the next one in the lane still runs.
        return if (res is Result.Failure) Result.success() else res
    }

    private suspend fun run(id: Long, steps: Set<String>, force: Boolean, bulk: Boolean): Result {
        var row = dao.get(id) ?: return Result.failure()
        // This exact job was already stopped by Android's time limit and its partial transcript saved: don't loop.
        if (timeoutMarks().getString(id.toString(), null) == this.id.toString()) return Result.failure()
        if (row.fileMissing) {
            dao.setStatus(id, Status.FAILED, "Audio file is missing"); return Result.failure()
        }
        val settings = graph.settings.get()

        try {
            // A step this request already finished isn't done again when Android stops and restarts the request
            // (it does when the app leaves the screen): that re-paid for transcripts and then hit the upload limit.
            if (STEP_EXPORT in steps && !isDone(STEP_EXPORT)) { export(row, settings.webhookUrl); markDone(STEP_EXPORT) }

            if (STEP_TRANSCRIBE in steps && !isDone(STEP_TRANSCRIBE) &&
                (force || row.transcriptText == null || row.providerJobId != null)
            ) {
                when (val r = transcribe(row, force)) {
                    is Outcome.Retry -> {
                        Logx.i(TAG, "call $id: retry later (attempt $runAttemptCount): ${r.reason}")
                        return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else fail(id, r.reason, bulk)
                    }
                    is Outcome.Fail -> return fail(id, r.reason, bulk)
                    Outcome.Ok -> markDone(STEP_TRANSCRIBE)
                }
                row = dao.get(id)!!
            }

            if (STEP_ANALYZE in steps && !isDone(STEP_ANALYZE) && row.transcriptText != null &&
                (force || row.verdict == null || STEP_TRANSCRIBE in steps)
            ) {
                analyze(row)
                markDone(STEP_ANALYZE)
                row = dao.get(id)!!
            }
            if (!bulk) graph.notifier.notifyResult(row)
            Logx.i(TAG, "call $id: done (${row.status})")
            runCatching { graph.drive.backupSoon() }.onFailure { Logx.w(TAG, "couldn't queue the Drive backup", it) }
            return Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            Logx.w(TAG, "call $id: stopped by Android (${stopReasonName(stopReason)}), it runs again later")
            throw e // stopped by WorkManager; it reschedules (or the time-limit handler already recorded why)
        } catch (e: ProviderError) {
            Logx.w(TAG, "call $id: ${e.message}")
            return if (e.retryable && runAttemptCount < MAX_ATTEMPTS) {
                dao.setStatus(id, dao.get(id)?.status ?: row.status, "${e.message} — will try again"); Result.retry()
            } else fail(id, e.message ?: "error", bulk)
        } catch (e: java.io.IOException) {
            // A network failure in another step (export, analysis): wait for the connection like the upload does.
            val msg = app.callscribe.providers.networkMessage("the server", e)
            Logx.w(TAG, "call $id: $msg", e)
            return if (runAttemptCount < MAX_ATTEMPTS) {
                dao.setStatus(id, dao.get(id)?.status ?: row.status, "$msg — will try again"); Result.retry()
            } else fail(id, msg, bulk)
        } catch (e: Exception) {
            Logx.e(TAG, "call $id: processing failed (attempt $runAttemptCount)", e)
            return if (runAttemptCount < 2) Result.retry() else fail(id, e.message ?: e.javaClass.simpleName, bulk)
        }
    }

    /** "wifi", "cellular (no internet)", "none": what Android reports when the run starts. */
    private fun networkState(): String = runCatching {
        val cm = applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities) ?: return "none"
        val kind = when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        kind + if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "" else " (no internet)"
    }.getOrDefault("unknown")

    private fun stopReasonName(r: Int) = workStopReason(r)

    private suspend fun fail(id: Long, reason: String, bulk: Boolean = false): Result {
        Logx.w(TAG, "call $id: failed: $reason")
        dao.setStatus(id, Status.FAILED, reason)
        if (!bulk) dao.get(id)?.let { graph.notifier.notifyResult(it) }
        return Result.failure()
    }

    private sealed interface Outcome {
        data object Ok : Outcome
        data class Retry(val reason: String) : Outcome
        data class Fail(val reason: String) : Outcome
    }

    private suspend fun transcribe(row0: RecordingEntity, force: Boolean): Outcome {
        val settings = graph.settings.get()
        val tr = graph.providers.transcriber(settings)
            ?: return Outcome.Fail("No transcription provider selected")
        if (!tr.isConfigured()) return Outcome.Fail("Transcription provider is not set up (Settings → Providers)")
        if (tr is LocalTranscriber) return transcribeOnDevice(row0, tr)

        var row = row0
        // Resume a job submitted by an earlier attempt instead of paying twice.
        var jobId = row.providerJobId.takeIf { row.transcriberId == tr.id && !(force && runAttemptCount == 0) }
        var diarize = true
        // A job whose result expired, or whose speaker separation broke, is sent once more (counted in MAX_SUBMITS).
        while (true) {
            if (jobId == null) {
                val submits = submitCounts().getInt(this.id.toString(), 0)
                if (submits >= MAX_SUBMITS) {
                    return Outcome.Fail("Gave up after $submits attempts on the transcription server, to avoid paying again. Tap Transcribe to try once more.")
                }
                submitCounts().edit().putInt(this.id.toString(), submits + 1).apply()
                dao.setStatus(row.id, Status.TRANSCRIBING)
                val audio = loadAudio(row, tr.maxUploadBytes, diarize)
                Logx.i(TAG, "call ${row.id}: uploading ${audio.bytes.size / 1024} KB (${row.durationMs / 1000} s audio), paid upload ${submits + 1} of $MAX_SUBMITS")
                jobId = try {
                    tr.submit(audio)
                } catch (e: ProviderError) {
                    // Never reached the server (no connection): not a paid attempt, so it doesn't use one up.
                    if (e.notSent) {
                        submitCounts().edit().putInt(this.id.toString(), submits).apply()
                        Logx.i(TAG, "call ${row.id}: upload didn't reach the server, not counted")
                    }
                    throw e
                }
                Logx.i(TAG, "call ${row.id}: submitted")
                row = dao.get(row.id)!!.copy(providerJobId = jobId, transcriberId = tr.id, status = Status.TRANSCRIBING, error = null)
                dao.update(row)
            }

            // Poll inside this attempt for as long as Android lets a background job run (10 min): once the app hands back
            // to WorkManager, a retry can be held back for an hour, longer than RunPod keeps the result.
            val deadline = System.currentTimeMillis() + POLL_MS
            var lastStatus: String? = null
            var expired = false
            while (System.currentTimeMillis() < deadline && !expired) {
                when (val st = tr.poll(jobId!!)) {
                    is TranscriptionState.Pending -> {
                        if (st.status != lastStatus) Logx.i(TAG, "call ${row.id}: provider status ${st.status}")
                        lastStatus = st.status
                        dao.update(dao.get(row.id)!!.copy(error = "Provider status: ${st.status}"))
                        delay(4_000)
                    }
                    is TranscriptionState.Failed -> {
                        dao.update(dao.get(row.id)!!.copy(providerJobId = null))
                        if (st.resubmit) {
                            Logx.w(TAG, "call ${row.id}: ${st.message}; sending again")
                            jobId = null; expired = true
                        } else if (st.withoutDiarize && diarize) {
                            Logx.w(TAG, "call ${row.id}: speaker separation failed (${st.message.take(120)}); sending again without it")
                            diarize = false; jobId = null; expired = true
                        } else {
                            return if (st.retryable) Outcome.Retry(st.message) else Outcome.Fail(st.message)
                        }
                    }
                    is TranscriptionState.Done -> {
                        Logx.i(TAG, "call ${row.id}: transcribed, cost ${st.cost?.usd}")
                        saveTranscript(row.id, tr.id, st)
                        return Outcome.Ok
                    }
                }
            }
            if (!expired) return Outcome.Retry("Still waiting for the transcription server")
        }
    }

    private suspend fun saveTranscript(id: Long, transcriberId: String, st: TranscriptionState.Done) {
        val segs = segJson.encodeToString(ListSerializer(Segment.serializer()), st.transcript.segments)
        val cur = dao.get(id)!!
        dao.update(
            cur.copy(
                transcriptText = st.transcript.text,
                transcriptJson = segs,
                transcriberId = transcriberId,
                providerJobId = null,
                // Costs accumulate across re-transcriptions: it's what was actually spent on this call.
                transcriptionCostUsd = (cur.transcriptionCostUsd ?: 0.0) + (st.cost?.usd ?: 0.0),
                transcriptionGpuMs = (cur.transcriptionGpuMs ?: 0) + (st.cost?.gpuMs ?: 0),
                status = Status.TRANSCRIBED,
                error = null,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    /**
     * Runs the model on the phone. Can take minutes for long calls, so the worker asks to become a foreground service
     * with a progress notification; if Android refuses (app in the background), it carries on as a normal worker.
     */
    private suspend fun transcribeOnDevice(row: RecordingEntity, tr: LocalTranscriber): Outcome {
        dao.setStatus(row.id, Status.TRANSCRIBING)
        val note = TranscribeProgress(applicationContext, row)
        try {
            setForeground(note.foregroundInfo(0))
        } catch (e: Exception) {
            Logx.i(TAG, "running on-device transcription without a foreground service: ${e.message}")
        }
        val partial = java.util.Collections.synchronizedList(mutableListOf<Segment>())
        val st = try {
            tr.transcribeLocal(
                Uri.parse(row.uri),
                onProgress = { pct ->
                    note.update(pct)
                    if (pct % 10 == 0) setProgressAsync(androidx.work.workDataOf("progress" to pct))
                },
                onSegment = { partial += it },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (stopReason == WorkInfo.STOP_REASON_TIMEOUT || stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) {
                withContext(NonCancellable) { onTimeLimit(row, partial.toList()) }
            }
            throw e
        } finally {
            note.cancel()
        }
        return when (st) {
            is TranscriptionState.Done -> { saveTranscript(row.id, (tr as app.callscribe.providers.Transcriber).id, st); Outcome.Ok }
            is TranscriptionState.Failed -> if (st.retryable) Outcome.Retry(st.message) else Outcome.Fail(st.message)
            is TranscriptionState.Pending -> Outcome.Retry(st.status)
        }
    }

    private fun loadAudio(row: RecordingEntity, maxBytes: Long, diarize: Boolean = true): AudioInput {
        val uri = Uri.parse(row.uri)
        if (row.sizeBytes in 1..maxBytes) {
            val bytes = applicationContext.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            return AudioInput(bytes, "audio/mp4", row.displayName, row.durationMs, diarize)
        }
        val compressed = AudioCompressor(applicationContext).compress(uri)
        if (compressed.size > maxBytes) {
            throw ProviderError("Recording too long for this provider even after compression (${compressed.size / 1_000_000} MB)", false)
        }
        return AudioInput(compressed, "audio/mp4", row.displayName, row.durationMs, diarize)
    }

    /** Paid submissions made by this work request (keyed by its WorkManager id), see [MAX_SUBMITS]. */
    private fun submitCounts() = applicationContext.getSharedPreferences("submits", Context.MODE_PRIVATE)

    /** Steps this work request has finished (keyed by its WorkManager id), kept across Android's stops and restarts. */
    private fun progress() = applicationContext.getSharedPreferences("process_progress", Context.MODE_PRIVATE)
    private fun isDone(step: String) = step in progress().getString(this.id.toString(), "").orEmpty().split(',')
    private fun markDone(step: String) {
        val done = progress().getString(this.id.toString(), "").orEmpty().split(',').filter { it.isNotBlank() } + step
        progress().edit().putString(this.id.toString(), done.joinToString(",")).apply()
    }

    private fun timeoutMarks() = applicationContext.getSharedPreferences("ondevice_timeouts", Context.MODE_PRIVATE)

    /**
     * Android stopped an on-device transcription at its background time limit (10 min without a foreground service).
     * Keep what was transcribed, say why, and mark this job so WorkManager's automatic re-run doesn't start over in a loop.
     */
    private suspend fun onTimeLimit(row: RecordingEntity, partial: List<Segment>) {
        timeoutMarks().edit().putString(row.id.toString(), id.toString()).apply()
        val doneMin = (partial.lastOrNull()?.end ?: 0.0) / 60
        val reason = "Android stopped the transcription after 10 minutes in the background" +
            (if (partial.isNotEmpty()) " — transcript covers only the first %.0f min".format(doneMin) else "") +
            ". Open CallScribe and tap Transcribe to finish it."
        val cur = dao.get(row.id) ?: return
        dao.update(
            cur.copy(
                transcriptText = if (partial.isNotEmpty()) SegmentAssembler.join(partial) else cur.transcriptText,
                transcriptJson = if (partial.isNotEmpty()) segJson.encodeToString(ListSerializer(Segment.serializer()), partial) else cur.transcriptJson,
                status = Status.FAILED,
                error = reason,
                updatedAt = System.currentTimeMillis(),
            )
        )
        dao.get(row.id)?.let { graph.notifier.notifyResult(it) }
    }

    private suspend fun analyze(row: RecordingEntity) {
        val settings = graph.settings.get()
        val an = graph.providers.analyzer(settings) ?: return
        if (!an.isConfigured()) return
        dao.setStatus(row.id, Status.ANALYZING)
        Logx.i(TAG, "call ${row.id}: analyzing with ${an.id}")
        val time = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm")
            .format(Instant.ofEpochSecond(row.callTimeSec).atZone(ZoneId.systemDefault()))
        val meta = CallMeta(row.counterparty, row.samsungLabel, row.labelKind.name, row.durationMs / 1000, time)
        // Speaker-labelled when speaker separation ran, so the AI can tell who said what.
        val segments = row.transcriptJson?.let {
            runCatching { segJson.decodeFromString(ListSerializer(Segment.serializer()), it) }.getOrNull()
        }.orEmpty()
        val res = an.analyze(SpeakerTranscript.build(segments, row.transcriptText!!), meta)
        val cur = dao.get(row.id)!!
        dao.update(
            cur.copy(
                analyzerId = an.id,
                analysisJson = res.rawJson,
                summary = res.analysis.summary_he,
                verdict = res.analysis.verdict,
                spamConfidence = res.analysis.spam_confidence,
                category = res.analysis.category,
                callerIntent = res.analysis.caller_intent,
                relationship = if (cur.relationshipManual) cur.relationship else Relationship.fromKey(res.analysis.relationship),
                analysisCostUsd = (cur.analysisCostUsd ?: 0.0) + (res.cost?.usd ?: 0.0),
                analysisInputTokens = (cur.analysisInputTokens ?: 0) + res.inputTokens,
                analysisOutputTokens = (cur.analysisOutputTokens ?: 0) + res.outputTokens,
                status = Status.ANALYZED,
                error = null,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    private suspend fun export(row: RecordingEntity, url: String) {
        if (url.isBlank()) return
        val bytes = applicationContext.contentResolver.openInputStream(Uri.parse(row.uri))!!.use { it.readBytes() }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", row.displayName, bytes.toRequestBody("audio/mp4".toMediaType()))
            .addFormDataPart("display_name", row.displayName)
            .addFormDataPart("counterparty", row.counterparty ?: "")
            .addFormDataPart("label", row.samsungLabel ?: row.labelKind.name)
            .addFormDataPart("call_time", row.callTimeSec.toString())
            .addFormDataPart("duration_ms", row.durationMs.toString())
            .build()
        val req = Request.Builder().url(url).post(body).apply {
            graph.secrets.get(SecretStore.Key.WEBHOOK_TOKEN)?.let { header("Authorization", "Bearer $it") }
        }.build()
        app.callscribe.providers.HttpLog.builder().build().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ProviderError("Webhook HTTP ${resp.code}", resp.code >= 500)
        }
        dao.update(dao.get(row.id)!!.copy(exportedAt = System.currentTimeMillis()))
    }
}

/** Android's stop reasons for background work (WorkInfo.STOP_REASON_*), in words. */
fun workStopReason(r: Int) = when (r) {
    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled"
    WorkInfo.STOP_REASON_PREEMPT -> "pre-empted by other work"
    WorkInfo.STOP_REASON_TIMEOUT -> "time limit"
    WorkInfo.STOP_REASON_DEVICE_STATE -> "device state (Doze)"
    WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery low"
    WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "charger unplugged"
    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "network lost"
    WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "device no longer idle"
    WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage low"
    WorkInfo.STOP_REASON_QUOTA -> "background quota used up"
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background restriction (battery setting)"
    WorkInfo.STOP_REASON_APP_STANDBY -> "app standby"
    WorkInfo.STOP_REASON_USER -> "stopped by the user"
    WorkInfo.STOP_REASON_SYSTEM_PROCESSING -> "system"
    WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "app launch expected"
    WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> "foreground time limit"
    else -> "reason $r"
}
