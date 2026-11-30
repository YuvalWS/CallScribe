package app.callscribe.providers

import app.callscribe.data.AppSettings
import app.callscribe.data.SecretStore
import kotlinx.serialization.Serializable

@Serializable
data class Segment(
    val start: Double,
    val end: Double,
    val text: String,
    val speaker: String? = null,
)

data class Transcript(
    val text: String,
    val segments: List<Segment>,
    val language: String,
    val rawJson: String,
)

data class Cost(val usd: Double, val detail: String, val gpuMs: Long? = null)

sealed interface TranscriptionState {
    data class Pending(val status: String) : TranscriptionState
    data class Done(val transcript: Transcript, val cost: Cost?) : TranscriptionState
    /**
     * [resubmit]: the job is gone on the provider's side (e.g. its result expired) — sending the audio again can work.
     * [withoutDiarize]: speaker separation broke on this audio — sending it again without separation can work.
     */
    data class Failed(
        val message: String, val retryable: Boolean, val resubmit: Boolean = false, val withoutDiarize: Boolean = false,
    ) : TranscriptionState
}

/** [diarize]: speaker separation allowed for this upload (off when resending after it failed). */
class AudioInput(val bytes: ByteArray, val mimeType: String, val fileName: String, val durationMs: Long = 0, val diarize: Boolean = true)

/** Speech-to-text provider. Async by design: submit returns a job handle that survives worker restarts. */
interface Transcriber {
    val id: String
    val displayName: String
    /** Largest audio payload (bytes) this provider accepts; larger files are compressed first. */
    val maxUploadBytes: Long
    fun isConfigured(): Boolean
    /** Free check (no transcription): returns a human-readable status or throws ProviderError. */
    suspend fun test(): String
    suspend fun submit(audio: AudioInput): String
    suspend fun poll(handle: String): TranscriptionState
    /** Stops a submitted job on the provider's side so it stops costing money. Best effort; default: nothing to do. */
    suspend fun cancel(handle: String) {}
}

data class CallMeta(
    val counterparty: String?,
    val samsungLabel: String?,
    val labelKind: String,
    val durationSec: Long,
    val localTime: String,
)

@Serializable
data class Analysis(
    val summary_he: String,
    val verdict: String,
    val spam_confidence: Double,
    val category: String,
    val caller_intent: String,
    val action_items: List<String> = emptyList(),
    /** One of [app.callscribe.data.Relationship] keys; map with Relationship.fromKey (unknown → other). */
    val relationship: String = "other",
)

data class AnalysisResult(val analysis: Analysis, val rawJson: String, val cost: Cost?, val inputTokens: Long, val outputTokens: Long)

/** LLM that summarizes a call and judges spam. */
interface CallAnalyzer {
    val id: String
    val displayName: String
    fun isConfigured(): Boolean
    /** Free check (no generation): returns a human-readable status or throws ProviderError. */
    suspend fun test(): String
    suspend fun analyze(transcript: String, meta: CallMeta): AnalysisResult
}

/** [notSent]: the request never reached the provider (no connection), so nothing was charged. */
class ProviderError(message: String, val retryable: Boolean, val notSent: Boolean = false) : Exception(message)

/** A plain-language reason for a network failure. Pure — unit-tested. */
fun networkMessage(provider: String, e: java.io.IOException): String = when (e) {
    is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException ->
        "No internet connection: couldn't reach $provider"
    is java.net.SocketTimeoutException -> "$provider didn't answer in time"
    else -> "The connection to $provider broke off (${e.javaClass.simpleName})"
}

/** Maps provider ids to implementations built from the current settings. Add new providers here. */
class ProviderRegistry(
    private val secrets: SecretStore,
    private val models: app.callscribe.providers.ondevice.ModelStore? = null,
) {
    val transcriberIds = listOf("ivrit-runpod", app.callscribe.providers.ondevice.OnDeviceTranscriber.ID)
    val analyzerIds = listOf("gemini", "openrouter", "claude")

    fun transcriber(s: AppSettings): Transcriber? = when (s.transcriberId) {
        "ivrit-runpod" -> app.callscribe.providers.ivrit.IvritRunPodTranscriber(
            endpointId = s.runpodEndpointId,
            apiKey = secrets.get(SecretStore.Key.RUNPOD_API_KEY),
            model = s.runpodModel,
            diarize = s.diarize,
            pricePerSec = s.runpodPricePerSec,
            baseUrl = s.runpodBaseUrl,
        )
        app.callscribe.providers.ondevice.OnDeviceTranscriber.ID -> models?.let {
            app.callscribe.providers.ondevice.OnDeviceTranscriber(it, threads = s.onDeviceThreads)
        }
        else -> null
    }

    /** True when the selected transcriber runs on the phone (no network needed, may need charging). */
    fun isOnDevice(s: AppSettings) = s.transcriberId == app.callscribe.providers.ondevice.OnDeviceTranscriber.ID

    fun analyzer(s: AppSettings): CallAnalyzer? = when (s.analyzerId) {
        "claude" -> app.callscribe.providers.claude.ClaudeAnalyzer(
            apiKey = secrets.get(SecretStore.Key.ANTHROPIC_API_KEY),
            model = s.claudeModel,
        )
        "gemini" -> app.callscribe.providers.gemini.GeminiAnalyzer(
            apiKey = secrets.get(SecretStore.Key.GEMINI_API_KEY),
            model = s.geminiModel, rpm = s.geminiRpm,
            priceInPerM = s.geminiPriceIn, priceOutPerM = s.geminiPriceOut,
        )
        "openrouter" -> app.callscribe.providers.openrouter.OpenRouterAnalyzer(
            apiKey = secrets.get(SecretStore.Key.OPENROUTER_API_KEY),
            model = s.openrouterModel,
        )
        else -> null
    }
}
