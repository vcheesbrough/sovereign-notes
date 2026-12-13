package link.desync.sovereignnotes.telemetry

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class OtlpHttpTransportTest {
    private val now = 1_000_000L

    private fun transport(
        token: () -> String?,
        expiry: Long?,
    ) = OtlpHttpTransport(
        serverBaseUrl = "http://127.0.0.1:9",
        accessToken = token,
        accessTokenExpiry = { expiry },
        nowEpochSeconds = { now },
    )

    private fun transport(
        token: String?,
        expiry: Long?,
    ) = transport({ token }, expiry)

    @Test
    fun readyWithAnUnexpiredToken() {
        assertTrue(transport("token", now + 3600).isReady())
    }

    @Test
    fun readyWhenTheExpiryIsUnknown() {
        assertTrue(transport("token", null).isReady())
    }

    // An export with it would be a certain 401: the batch lost, and a refresh
    // budget spent. Not ready keeps the items queued instead.
    @Test
    fun notReadyWithAnExpiredOrNearlyExpiredToken() {
        assertFalse(transport("token", now - 1).isReady())
        assertFalse(transport("token", now + 10).isReady())
    }

    @Test
    fun notReadyWithoutAToken() {
        assertFalse(transport(null, null).isReady())
        assertFalse(transport("", now + 3600).isReady())
    }

    // The token is read per request: a refresh by the app's OIDC stack is seen
    // on the next call, with no re-initialisation — which is also how the
    // runtime recognises that a 401 has been answered with a new token.
    @Test
    fun theTokenIsReadPerRequest() {
        var current = "first"
        val transport = transport({ current }, null)
        val before = transport.credentialId()
        current = "second"
        assertNotEquals(before, transport.credentialId())
        current = ""
        assertNull(transport.credentialId())
    }

    // Without a session the config route cannot be asked, and nothing is sent
    // to find out: not yet, rather than no.
    @Test
    fun noTokenMeansNotYet() {
        assertEquals(ConfigFetch.NotYet, transport(null, null).fetchConfig())
    }

    // Port 9 refuses at once: a transport failure is "not answered yet", asked
    // again on a later tick — never the server's "no configuration".
    @Test
    fun anUnreachableServerMeansNotYet() {
        assertEquals(ConfigFetch.NotYet, transport("token", null).fetchConfig())
    }

    @Test
    fun anUnreachableIngestIsRetryable() {
        assertEquals(
            ExportOutcome.Retryable(null),
            transport("token", null).send("http://127.0.0.1:9", Signal.Traces, "{}"),
        )
    }

    // otlp-collector-oidc #698 shifts a request's timestamps by its receive
    // time less this header, so it must be the device's clock in Unix
    // nanoseconds — the unit the spans are stamped in — on every export.
    @Test
    fun anExportStatesTheDeviceClockInUnixNanoseconds() {
        MockWebServer().use { ingest ->
            ingest.start()
            ingest.enqueue(MockResponse(code = 200))
            val before = System.currentTimeMillis()
            val outcome =
                OtlpHttpTransport(serverBaseUrl = "http://127.0.0.1:9", accessToken = { "token" })
                    .send(ingest.url("/").toString(), Signal.Traces, "{}")
            val after = System.currentTimeMillis()

            assertEquals(ExportOutcome.Accepted, outcome)
            val header = ingest.takeRequest(5, TimeUnit.SECONDS)!!.headers[CLIENT_TIME_HEADER].orEmpty()
            assertTrue("decimal digits only: '$header'", header.matches(Regex("[1-9][0-9]*")))
            val nanos = header.toLong()
            assertTrue("not before the send, in nanoseconds", nanos >= before * NANOS_PER_MILLI)
            assertTrue("not after the send, in nanoseconds", nanos < (after + 1) * NANOS_PER_MILLI)
        }
    }

    // A retry states the time it is sent at, not the first attempt's: a stale
    // value would shift the batch by however long it waited.
    @Test
    fun eachAttemptStatesItsOwnTime() {
        MockWebServer().use { ingest ->
            ingest.start()
            ingest.enqueue(MockResponse(code = 503))
            ingest.enqueue(MockResponse(code = 200))
            var clock = 1_700_000_000_000_000_000L
            val transport =
                OtlpHttpTransport(
                    serverBaseUrl = "http://127.0.0.1:9",
                    accessToken = { "token" },
                    clientTimeUnixNanos = { clock },
                )
            val endpoint = ingest.url("/").toString()

            assertEquals(ExportOutcome.Retryable(503), transport.send(endpoint, Signal.Logs, "{}"))
            clock += 2_000_000_000L
            assertEquals(ExportOutcome.Accepted, transport.send(endpoint, Signal.Logs, "{}"))

            val first = ingest.takeRequest(5, TimeUnit.SECONDS)!!
            val retry = ingest.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("1700000000000000000", first.headers[CLIENT_TIME_HEADER])
            assertEquals("1700000002000000000", retry.headers[CLIENT_TIME_HEADER])
        }
    }

    // Stamped by a network interceptor, so every network attempt inside one
    // export call reads the clock afresh — not only the runtime's retries,
    // which are separate calls. OkHttp's own follow-ups (a silent retry on a
    // dead connection, a redirect hop) re-run network interceptors but not
    // application ones, and never re-run `send()`. The exporter follows no
    // redirects, so a client that does is injected to force a second hop
    // within one `send()`: stamped once per call (in `send()`, or by an
    // application interceptor), both hops would carry the same value.
    @Test
    fun everyNetworkAttemptWithinOneExportStatesItsOwnTime() {
        MockWebServer().use { ingest ->
            ingest.start()
            ingest.enqueue(
                MockResponse
                    .Builder()
                    .code(307)
                    .addHeader("Location", ingest.url("/v1/traces-again").toString())
                    .build(),
            )
            ingest.enqueue(MockResponse(code = 200))
            var clock = 5L
            val transport =
                OtlpHttpTransport(
                    serverBaseUrl = "http://127.0.0.1:9",
                    accessToken = { "token" },
                    clientTimeUnixNanos = { clock++ },
                    // The application interceptor puts a stale value on the
                    // request, so each hop proves the stamp replaces it.
                    http =
                        OkHttpClient
                            .Builder()
                            .followRedirects(true)
                            .addInterceptor { chain ->
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .header(CLIENT_TIME_HEADER, "1")
                                        .build(),
                                )
                            }.build(),
                )

            assertEquals(
                ExportOutcome.Accepted,
                transport.send(ingest.url("/").toString(), Signal.Traces, "{}"),
            )

            val first = ingest.takeRequest(5, TimeUnit.SECONDS)!!
            val hop = ingest.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/v1/traces", first.target)
            assertEquals("/v1/traces-again", hop.target)
            assertEquals(listOf("5"), first.headers.values(CLIENT_TIME_HEADER))
            // Replaced on every hop, not added beside the stale value the
            // application interceptor put there.
            assertEquals(listOf("6"), hop.headers.values(CLIENT_TIME_HEADER))
        }
    }

    // The header is the ingest's business: the config fetch goes to the app's
    // own server, which has no use for it.
    @Test
    fun theConfigFetchDoesNotStateTheClock() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse(code = 204))
            OtlpHttpTransport(
                serverBaseUrl = server.url("/").toString(),
                accessToken = { "token" },
            ).fetchConfig()
            val first = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertNull(first.headers[CLIENT_TIME_HEADER])
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
