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
