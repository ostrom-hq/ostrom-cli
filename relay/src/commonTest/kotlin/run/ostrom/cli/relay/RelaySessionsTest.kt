// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.relay

import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parametersOf
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The relay of `ostrom-sessions` (TeamCode's `SESSIONS_RELAY_ROUTES`, `sessionsRelayQuery`). */
class RelaySessionsTest {
    private val other = "00000000-0000-4000-8000-0000000000dd"
    private val config = relayConfig().copy(sessions = true)

    private fun ostrom() = FakeOstrom { request ->
        when (request.url.encodedPath) {
            "/api/v1/sessions" -> respond(SEGMENT, HttpStatusCode.OK, JSON)
            // an answer that names no type is given as JSON
            WAITS_WAKE -> respond("""{"ok":true}""", HttpStatusCode.OK)
            else -> respond("""{"ok":true}""", HttpStatusCode.OK, JSON)
        }
    }

    private suspend fun ApplicationTestBuilder.call(
        method: HttpMethod,
        path: String,
        keys: List<String> = emptyList(),
        token: String = CLIENT_TOKEN,
        body: String = "{}",
    ) = client.request(path) {
        this.method = method
        bearerAuth(token)
        keys.forEach { header(IDEMPOTENCY_KEY, it) }
        if (method == HttpMethod.Post) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
    }

    @Test
    fun theRelayRoutesAreTheToolsOnly() {
        val allowed = listOf(
            HttpMethod.Get to "/api/v1/cloud/sessions",
            HttpMethod.Get to "/api/v1/devices",
            HttpMethod.Post to "/api/v1/cloud/sessions",
            HttpMethod.Post to "/api/v1/cloud/sessions/$other/agent-messages",
        )
        for ((method, path) in allowed) {
            assertEquals(RelayTarget.Sessions, resolveTarget(method, path, config), "${method.value} $path")
            assertEquals(RelayTarget.NotFound, resolveTarget(method, path, relayConfig()), "without a session")
        }
        val refused = listOf(
            HttpMethod.Get to "/api/v1/cloud/sessions/$other",
            HttpMethod.Get to "/api/v1/cloud/sessions/$other/transcript",
            HttpMethod.Get to "/api/v1/devices/d1",
            HttpMethod.Get to "/api/v1/devices/d1/folders",
            HttpMethod.Post to "/api/v1/cloud/sessions/$other/pause",
            HttpMethod.Post to "/api/v1/cloud/sessions/$other/messages",
            HttpMethod.Post to "/api/v1/cloud/sessions/../x/agent-messages",
            HttpMethod.Post to "/api/v1/devices",
            HttpMethod.Delete to "/api/v1/cloud/sessions/$other",
            HttpMethod.Patch to "/api/v1/cloud/sessions",
        )
        for ((method, path) in refused) {
            assertEquals(RelayTarget.NotFound, resolveTarget(method, path, config), "${method.value} $path")
        }
        assertEquals(RelayTarget.Inbox(true), resolveTarget(HttpMethod.Post, "/inbox", config))
        assertEquals(RelayTarget.Inbox(false), resolveTarget(HttpMethod.Post, "/inbox", relayConfig()))
        assertEquals(RelayTarget.NotFound, resolveTarget(HttpMethod.Get, "/inbox", config))
    }

    @Test
    fun theDevicesAreReadWithTheirDetailsOnly() {
        val devices = "/api/v1/devices"
        assertTrue(acceptsQuery(HttpMethod.Get, devices, Parameters.Empty))
        assertTrue(acceptsQuery(HttpMethod.Get, devices, parametersOf("include", "folders,sessions")))
        assertFalse(acceptsQuery(HttpMethod.Get, devices, parametersOf("include", "push")))
        assertFalse(acceptsQuery(HttpMethod.Get, devices, parametersOf("member", "m2")))
        assertFalse(acceptsQuery(HttpMethod.Get, devices, parametersOf("include", listOf("folders", "sessions"))))
    }

    @Test
    fun theAgentsCapabilityAloneCallsTheToolsAndTheInboxIsAlsoTheStopHooks() {
        assertTrue(opens(RelayTarget.Sessions, hooks = false, client = true))
        assertFalse(opens(RelayTarget.Sessions, hooks = true, client = false))
        assertTrue(opens(RelayTarget.Inbox(false), hooks = true, client = false))
        assertFalse(opens(RelayTarget.Inbox(false), hooks = false, client = true))
        assertTrue(opens(RelayTarget.Inbox(true), hooks = false, client = true))
        assertFalse(opens(RelayTarget.Inbox(true), hooks = false, client = false))
        val ostrom = ostrom()
        relayTest(ostrom, config, clientToken = CLIENT_TOKEN) {
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Get, "/api/v1/devices", token = TOKEN).status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/devices").status)
        }
        assertEquals(1, ostrom.requests.size)
        val config = RelayConfig("s", "t", "u", "l", emptySet(), false, sessions = true)
        assertTrue(config.toString().endsWith("sessions=true)"))
    }

    @Test
    fun theRelayListsTheOrganizationsDirectoryOnlyAndRefusesOtherQueries() {
        val ostrom = ostrom()
        relayTest(ostrom, config, clientToken = CLIENT_TOKEN) {
            val directory = call(HttpMethod.Get, "/api/v1/cloud/sessions?scope=org&owner=ada&limit=5")
            assertEquals(HttpStatusCode.OK, directory.status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/devices?include=folders,sessions").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/devices").status)
            val sent = call(HttpMethod.Post, "/api/v1/cloud/sessions/$other/agent-messages", body = """{"text":"hi"}""")
            assertEquals("""{"ok":true}""", sent.bodyAsText())
            val started = call(HttpMethod.Post, "/api/v1/cloud/sessions", keys = listOf("k-1"))
            assertEquals(HttpStatusCode.OK, started.status)
            val relayed = ostrom.requests.size
            // The caller's own sessions in full, other filters, repeated parameters and queries on writes are refused.
            val queries = listOf(
                "/api/v1/cloud/sessions",
                "/api/v1/cloud/sessions?scope=own",
                "/api/v1/cloud/sessions?scope=org&state=running",
                "/api/v1/cloud/sessions?scope=org&scope=own",
                "/api/v1/cloud/sessions?scope=org&owner=a&owner=b",
                "/api/v1/devices?include=push",
                "/api/v1/devices?member=m2",
            )
            for (path in queries) assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Get, path).status, path)
            val onBehalf = call(HttpMethod.Post, "/api/v1/cloud/sessions?onBehalfOf=m2")
            assertEquals(HttpStatusCode.BadRequest, onBehalf.status)
            val twoKeys = call(HttpMethod.Post, "/api/v1/cloud/sessions", keys = listOf("a", "b"))
            assertEquals(HttpStatusCode.BadRequest, twoKeys.status)
            val badKey = call(HttpMethod.Post, "/api/v1/cloud/sessions", keys = listOf("a b"))
            assertEquals(HttpStatusCode.BadRequest, badKey.status)
            val large = call(HttpMethod.Post, "/api/v1/cloud/sessions", body = "x".repeat(SESSIONS_BODY_LIMIT + 1))
            assertEquals(HttpStatusCode.PayloadTooLarge, large.status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Get, "/api/v1/cloud/sessions/$other").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Post, "/api/v1/cloud/sessions/$other/pause").status)
            assertEquals(relayed, ostrom.requests.size, "refused calls never reach Ostrom")
            assertWhatWasSent(ostrom)
        }
    }

    private suspend fun assertWhatWasSent(ostrom: FakeOstrom) {
        val sent = ostrom.requests
        assertEquals(
            listOf(
                "GET /api/v1/cloud/sessions",
                "GET /api/v1/devices",
                "GET /api/v1/devices",
                "POST /api/v1/cloud/sessions/$other/agent-messages",
                "POST /api/v1/cloud/sessions",
            ),
            sent.map { "${it.method.value} ${it.url.encodedPath}" },
        )
        assertEquals("scope=org&owner=ada&limit=5", sent[0].url.encodedQuery)
        assertEquals("folders,sessions", sent[1].url.parameters["include"])
        assertEquals(SERVER, "${sent[0].url.protocol.name}://${sent[0].url.host}")
        for (request in sent) assertEquals(listOf("Bearer $AGENT_TOKEN"), request.headers.getAll("Authorization"))
        assertEquals("""{"text":"hi"}""", sent[3].body.toByteArray().decodeToString())
        assertEquals(listOf("k-1"), sent[4].headers.getAll(IDEMPOTENCY_KEY))
        assertEquals(null, sent[3].headers[IDEMPOTENCY_KEY])
    }

    @Test
    fun theInboxAsksWhatIsQueuedForTheKnownSessionWithoutWaiting() {
        val ostrom = ostrom()
        relayTest(ostrom, config, clientToken = CLIENT_TOKEN) {
            val before = call(HttpMethod.Post, "/inbox", token = TOKEN, body = """{"waitMillis":60000}""")
            assertEquals("""{"ok":true}""", before.bodyAsText())
            assertEquals(ContentType.Application.Json, before.contentType()?.withoutParameters())
            call(HttpMethod.Post, "/api/v1/sessions", token = TOKEN, body = """{"id":"claude-session-1"}""")
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Post, "/inbox").status)
            val wakes = ostrom.requests.filter { it.url.encodedPath == WAITS_WAKE }
            assertEquals(listOf(null, "claude-session-1~r2"), wakes.map { it.url.parameters["session"] })
            for (wake in wakes) {
                val body = wake.body.toByteArray().decodeToString()
                assertEquals("""{"waitMillis":0}""", body, "never what the caller sent")
                assertEquals(listOf("Bearer $AGENT_TOKEN"), wake.headers.getAll("Authorization"))
            }
        }
    }

    @Test
    fun withoutASessionTheAgentReadsNoInbox() {
        val ostrom = ostrom()
        relayTest(ostrom, relayConfig(), clientToken = CLIENT_TOKEN) {
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Post, "/inbox").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Post, "/api/v1/cloud/sessions").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Post, "/inbox", token = TOKEN).status)
        }
        assertEquals(1, ostrom.requests.size)
    }

    private companion object {
        const val SEGMENT = """{"session":{"id":"claude-session-1~r2","agentSessionId":"claude-session-1"}}"""
        val JSON = headersOf("Content-Type", "application/json")
    }
}
