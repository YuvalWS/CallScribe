package app.callscribe

import app.callscribe.providers.TranscriptionState
import app.callscribe.providers.ivrit.IvritRunPodTranscriber
import app.callscribe.ui.LogView
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogAndExpiryTest {
    @Test fun logEntriesKeepStackTracesWithTheirLine() {
        val text = """
            11-26 16:42:10.001 I ProcessWorker: call 5: submitted
            11-26 17:33:28.120 W ProcessWorker: provider error
            java.io.IOException: boom
                at a.b.c(X.kt:1)
            11-26 17:33:29.000 E Crash: uncaught
        """.trimIndent()
        val e = LogView.entries(text)
        assertEquals(listOf('I', 'W', 'E'), e.map { it.level })
        assertTrue(e[1].text.endsWith("at a.b.c(X.kt:1)"))
        assertEquals(listOf(false, true, true), e.map { it.problem })
        assertTrue(LogView.entries("").isEmpty())
    }

    /** The cause chain comes first, so a release-build error is readable without the name map. */
    @Test fun errorDescriptionShowsTheCauseChain() {
        val e = java.io.IOException("Failed to connect", java.net.ConnectException("ECONNABORTED"))
        val lines = Logx.describe(e).lines()
        assertEquals("java.io.IOException: Failed to connect", lines[0])
        assertEquals("  caused by java.net.ConnectException: ECONNABORTED", lines[1])
        assertTrue(lines[2].startsWith("    at "))
        assertTrue(lines.size <= 2 + 8)
    }

    /** RunPod answers 404 once a finished job's result is older than 30 minutes: the app should send it again. */
    @Test fun expiredJobAsksForResubmit() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("""{"error":"request does not exist"}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val tr = IvritRunPodTranscriber("ep", "key", "m", false, 0.00034, http = http)
        val st = tr.poll("job") as TranscriptionState.Failed
        assertTrue(st.resubmit)
        assertFalse(st.retryable)
    }

    /** ivrit.ai's speaker separation breaks on some recordings: such a failure asks to resend without it. */
    @Test fun speakerSeparationFailureAsksForPlainResend() {
        val failed = """{"status":"FAILED","error":"handler: Argument #4: Padding size should be less than the corresponding input dimension, but got: padding (2, 2) at dimension 2 of input [1, 80, 2]"}"""
        val st = IvritRunPodTranscriber.parseStatus(failed, 0.00034) as TranscriptionState.Failed
        assertTrue(st.withoutDiarize)
        val other = IvritRunPodTranscriber.parseStatus("""{"status":"FAILED","error":"handler: CUDA out of memory"}""", 0.00034) as TranscriptionState.Failed
        assertFalse(other.withoutDiarize)
    }

    /** The resend really goes without speaker separation (the plain engine). */
    @Test fun resendWithoutDiarizeUsesThePlainEngine() {
        var sent = ""
        submitWith { chain ->
            val buf = okio.Buffer(); chain.request().body!!.writeTo(buf); sent = buf.readUtf8()
            throw java.net.SocketTimeoutException("timeout")
        }.let { }
        assertTrue(sent.contains("\"engine\":\"faster-whisper\"")) // 30 s audio, diarize=false in submitWith's transcriber
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val buf = okio.Buffer(); chain.request().body!!.writeTo(buf); sent = buf.readUtf8()
            throw java.net.SocketTimeoutException("timeout")
        }.build()
        val tr = IvritRunPodTranscriber("ep", "key", "m", true, 0.00034, http = http)
        fun send(diarize: Boolean) = runBlocking {
            runCatching { tr.submit(app.callscribe.providers.AudioInput(ByteArray(3000), "audio/mp4", "x.m4a", 60_000, diarize)) }
            sent
        }
        assertTrue(send(true).contains("\"diarize\":true"))
        assertTrue(send(false).contains("\"diarize\":false"))
        assertTrue(sent.contains("\"engine\":\"faster-whisper\""))
    }

    private fun submitWith(interceptor: okhttp3.Interceptor): app.callscribe.providers.ProviderError = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val tr = IvritRunPodTranscriber("ep", "key", "m", false, 0.00034, http = http)
        try {
            tr.submit(app.callscribe.providers.AudioInput(ByteArray(3000), "audio/mp4", "x.m4a", 30_000)); error("no error")
        } catch (e: app.callscribe.providers.ProviderError) { e }
    }

    /** No connection: the upload never left the phone, so it must not count as a paid attempt. */
    @Test fun noConnectionIsNotAPaidUpload() {
        val e = submitWith { throw java.net.UnknownHostException("Unable to resolve host \"api.runpod.ai\"") }
        assertTrue(e.notSent)
        assertTrue(e.retryable)
        assertEquals("No internet connection: couldn't reach RunPod", e.message)
    }

    /** The upload went out and the answer was lost: RunPod may have started the job, so it counts. */
    @Test fun lostAnswerAfterUploadCounts() {
        val e = submitWith { chain ->
            chain.request().body!!.writeTo(okio.Buffer())
            throw java.net.SocketTimeoutException("timeout")
        }
        assertFalse(e.notSent)
        assertTrue(e.retryable)
        assertEquals("RunPod didn't answer in time", e.message)
    }
}
