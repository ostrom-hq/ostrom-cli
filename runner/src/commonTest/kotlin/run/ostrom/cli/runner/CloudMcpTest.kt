// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.runner

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CloudMcpTest {
    private class Exchange {
        val requests = mutableListOf<HttpRequestData>()
        val bodies = mutableListOf<String>()
    }

    // The engine on the test's scheduler: the policy's time limit and a slow answer are both in virtual time.
    private fun TestScope.client(
        exchange: Exchange,
        answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClient {
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    exchange.requests += request
                    exchange.bodies += request.body.toByteArray().decodeToString()
                    answer(request)
                }
            },
        )
        return HttpClient(engine) {
            expectSuccess = false
            install(HttpTimeout)
        }
    }

    private suspend fun serve(
        client: HttpClient,
        vararg lines: String,
    ): List<String> {
        val input = ArrayDeque(lines.toList())
        val output = mutableListOf<String>()
        var first = true
        // As an agent does: the next message once the last one is answered (in virtual time).
        val read: suspend () -> String? = {
            if (!first) delay(1.seconds)
            first = false
            input.removeFirstOrNull()
        }
        val mcp = McpForwarder(client, "http://s", "/api/v1/artifacts/mcp", "agent-token", read) { output += it }
        val code = mcp.serve()
        assertEquals(0, code)
        return output
    }

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun eachLineIsPostedWithTheAgentTokenAndItsAnswerWritten() = runTest {
        val exchange = Exchange()
        val output = serve(
            client(exchange) { respond("""{"jsonrpc":"2.0","id":1,"result":{}}""", HttpStatusCode.OK, json) },
            """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""",
        )
        val request = exchange.requests.single()
        assertEquals("/api/v1/artifacts/mcp", request.url.encodedPath)
        assertEquals("Bearer agent-token", request.headers[HttpHeaders.Authorization])
        assertEquals("application/json, text/event-stream", request.headers[HttpHeaders.Accept])
        assertEquals("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", exchange.bodies.single())
        assertEquals(listOf("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n"), output)
    }

    @Test
    fun anEventStreamGivesItsDataLines() = runTest {
        val exchange = Exchange()
        val stream = "event: message\ndata: {\"id\":1}\n\ndata: {\"id\":2}\n"
        val output = serve(client(exchange) { respond(stream, HttpStatusCode.OK) }, """{"id":1,"method":"x"}""")
        assertEquals(listOf("{\"id\":1}\n", "{\"id\":2}\n"), output)
        val bare = serve(client(Exchange()) { respond("data: {\"id\":3}", HttpStatusCode.OK) }, """{"id":3}""")
        assertEquals(listOf("{\"id\":3}\n"), bare)
        val batch = serve(client(Exchange()) { respond("[{\"id\": 4}]", HttpStatusCode.OK) }, """[{"id":4}]""")
        assertEquals(listOf("[{\"id\":4}]\n"), batch)
    }

    @Test
    fun aNotificationsEmptyAnswerWritesNothingAndBlankLinesAreSkipped() = runTest {
        val exchange = Exchange()
        val output = serve(
            client(exchange) { respond("", HttpStatusCode.Accepted) },
            "  ",
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
        )
        assertEquals(1, exchange.requests.size)
        assertTrue(output.isEmpty())
    }

    @Test
    fun aRefusedRequestIsAnsweredWithAnErrorOfItsId() = runTest {
        val exchange = Exchange()
        val refused = client(exchange) { respond("no", HttpStatusCode.Unauthorized) }
        val output = serve(refused, """{"id":"a","method":"x"}""")
        val error = Json.parseToJsonElement(output.single()).jsonObject
        assertEquals("a", error["id"]?.jsonPrimitive?.content)
        val message = error["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content.orEmpty()
        assertEquals("Ostrom: Ostrom answered 401", message)
    }

    @Test
    fun aRefusedNotificationOrALineThatIsNotJsonGetsNoAnswer() = runTest {
        val exchange = Exchange()
        val output = serve(
            client(exchange) { respond("no", HttpStatusCode.BadGateway) },
            """{"jsonrpc":"2.0","method":"notifications/x"}""",
            "not json",
            "[1]",
            """{"id":null,"method":"x"}""",
        )
        assertEquals(4, exchange.requests.size)
        assertTrue(output.isEmpty())
    }

    @Test
    fun anUnreachableServerIsAnErrorWithoutItsMessage() = runTest {
        val exchange = Exchange()
        val output = serve(client(exchange) { error("secret detail") }, """{"id":7,"method":"x"}""")
        val message = output.single()
        assertTrue("could not be reached (IllegalStateException)" in message, message)
        assertFalse("secret detail" in message)
        val notification = serve(client(Exchange()) { error("down") }, """{"method":"notifications/x"}""")
        assertTrue(notification.isEmpty())
    }

    @Test
    fun aLongCallHoldsBackNoOtherMessage() = runTest {
        val exchange = Exchange()
        val output = mutableListOf<String>()
        val input = ArrayDeque(listOf("""{"id":1,"method":"tools/call"}""", """{"id":2,"method":"ping"}"""))
        val client = client(exchange) { request ->
            val slow = "tools/call" in request.body.toByteArray().decodeToString()
            if (slow) delay(60.seconds)
            respond(if (slow) """{"id":1}""" else """{"id":2}""", HttpStatusCode.OK, json)
        }
        McpForwarder(client, "http://s", "/r", "t", { input.removeFirstOrNull() }) { output += it }.serve()
        assertEquals(listOf("{\"id\":2}\n", "{\"id\":1}\n"), output)
    }

    @Test
    fun anEventsDataLinesMakeOneMessageOnOneLine() = runTest {
        val stream = "id: 4\r\nevent: message\r\ndata: {\"id\":1,\r\ndata:  \"result\": {}}\r\n\r\n: ping\r\n\r\n" +
            "data: not json\ndata: at all\n"
        val output = serve(client(Exchange()) { respond(stream, HttpStatusCode.OK) }, """{"id":1}""")
        assertEquals(listOf("{\"id\":1,\"result\":{}}\n", "not json at all\n"), output)
    }

    @Test
    fun aSessionTheServerNoLongerKnowsIsDropped() = runTest {
        val exchange = Exchange()
        var calls = 0
        val output = serve(
            client(exchange) {
                calls++
                when (calls) {
                    1 -> respond("""{"id":1}""", HttpStatusCode.OK, headersOf("Mcp-Session-Id", "S-1"))
                    2 -> respond("gone", HttpStatusCode.NotFound, headersOf("Mcp-Session-Id", "S-2"))
                    else -> respond("""{"id":3}""", HttpStatusCode.OK, json)
                }
            },
            """{"id":1,"method":"initialize"}""",
            """{"id":2,"method":"tools/list"}""",
            """{"id":3,"method":"initialize"}""",
        )
        assertEquals("S-1", exchange.requests[1].headers["Mcp-Session-Id"])
        assertNull(exchange.requests[2].headers["Mcp-Session-Id"])
        assertEquals(3, output.size)
    }

    @Test
    fun theServersMcpSessionIsSentBack() = runTest {
        val exchange = Exchange()
        val output = serve(
            client(exchange) {
                respond("""{"id":1}""", HttpStatusCode.OK, headersOf("Mcp-Session-Id", "S-1"))
            },
            """{"id":1,"method":"initialize"}""",
            """{"id":2,"method":"tools/list"}""",
        )
        assertNull(exchange.requests[0].headers["Mcp-Session-Id"])
        assertEquals("S-1", exchange.requests[1].headers["Mcp-Session-Id"])
        assertEquals(2, output.size)
    }

    private fun TestScope.servers(
        answers: Map<String, Pair<String, HttpStatusCode>>,
        exchange: Exchange = Exchange(),
        log: (String) -> Unit = {},
    ) =
        HttpCloudServers(
            client(exchange) { request ->
                val (body, status) = answers[request.url.encodedPath] ?: ("" to HttpStatusCode.NotFound)
                respond(body, status, json)
            },
            "http://s",
            log = log,
        )

    private val sessionsFeatures =
        """{"features":["runners.cloud.agent.v1","sessions.mcp.v1","runners.cloud.startrequests.v1"]}"""

    private fun sessionsAnswers(directory: Pair<String, HttpStatusCode>, features: String = sessionsFeatures) =
        mapOf(
            "/api/v1/capabilities" to (features to HttpStatusCode.OK),
            "/api/v1/cloud/sessions" to directory,
        )

    @Test
    fun theSessionToolsComeOnceTheDirectoryAnswersTheTokenWithTheirStartsWhenServed() = runTest {
        val exchange = Exchange()
        val logged = mutableListOf<String>()
        val page = """{"items":[]}""" to HttpStatusCode.OK
        val available = servers(sessionsAnswers(page), exchange) { logged += it }.available("agent-token")
        val expected = setOf(CloudMcpSession.WAITS, CloudMcpSession.SESSIONS, CloudMcpSession.SESSIONS_STARTS)
        assertEquals(expected, available)
        val probe = exchange.requests.single { it.url.encodedPath == "/api/v1/cloud/sessions" }
        assertEquals("scope=org&limit=1", probe.url.encodedQuery)
        assertEquals("Bearer agent-token", probe.headers[HttpHeaders.Authorization])
        assertTrue(logged.isEmpty())
        val noStarts = """{"features":["runners.cloud.agent.v1","sessions.mcp.v1"]}"""
        assertEquals(
            setOf(CloudMcpSession.WAITS, CloudMcpSession.SESSIONS),
            servers(sessionsAnswers(page, noStarts)).available("t"),
        )
    }

    @Test
    fun aTokenWithoutTheSessionScopeIsSaidInTheLogAndGetsNoSessionTools() = runTest {
        val logged = mutableListOf<String>()
        val scope = """{"error":{"type":"credential_scope","message":"no"}}""" to HttpStatusCode.Forbidden
        assertEquals(setOf(CloudMcpSession.WAITS), servers(sessionsAnswers(scope)) { logged += it }.available("t"))
        assertEquals(listOf(NO_SCOPE), logged)
        val refusals = listOf(
            """{"error":{"type":"forbidden"}}""" to HttpStatusCode.Forbidden,
            """{"error":"credential_scope"}""" to HttpStatusCode.Forbidden,
            """{"error":{}}""" to HttpStatusCode.Forbidden,
            """{"error":{"type":{}}}""" to HttpStatusCode.Forbidden,
            "no" to HttpStatusCode.Forbidden,
            "<html></html>" to HttpStatusCode.OK,
        )
        for (refusal in refusals) {
            val available = servers(sessionsAnswers(refusal)) { logged += it }.available("t")
            assertEquals(setOf(CloudMcpSession.WAITS), available, refusal.first)
        }
        assertEquals(1, logged.size, "only the missing scope is said")
    }

    @Test
    fun theDirectoryIsNotAskedWithoutTheFeatureOrABoundToken() = runTest {
        val exchange = Exchange()
        val unbound = """{"features":["sessions.mcp.v1"]}"""
        val page = """{"items":[]}""" to HttpStatusCode.OK
        assertTrue(servers(sessionsAnswers(page, unbound), exchange).available("t").isEmpty())
        val older = """{"features":["runners.cloud.agent.v1"]}"""
        assertEquals(setOf(CloudMcpSession.WAITS), servers(sessionsAnswers(page, older), exchange).available("t"))
        assertTrue(exchange.requests.none { it.url.encodedPath == "/api/v1/cloud/sessions" })
        val down = HttpCloudServers(
            client(Exchange()) { request ->
                when (request.url.encodedPath) {
                    "/api/v1/cloud/sessions" -> error("down")
                    "/api/v1/capabilities" -> respond(sessionsFeatures, HttpStatusCode.OK, json)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
            "http://s",
        )
        assertEquals(setOf(CloudMcpSession.WAITS), down.available("t"))
        val slow = HttpCloudServers(
            client(Exchange()) { request ->
                when (request.url.encodedPath) {
                    "/api/v1/cloud/sessions" -> delay(30.seconds).let { respond("{}", HttpStatusCode.OK, json) }
                    "/api/v1/capabilities" -> respond(sessionsFeatures, HttpStatusCode.OK, json)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            },
            "http://s",
        )
        assertEquals(setOf(CloudMcpSession.WAITS), slow.available("t"), "a directory that does not answer in time")
    }

    @Test
    fun theServersAreAskedWithTheAgentToken() = runTest {
        val exchange = Exchange()
        val available = servers(
            mapOf(
                "/api/v1/artifacts/policy" to ("""{"canPublish":true}""" to HttpStatusCode.OK),
                "/api/v1/memory/index" to ("""{"items":[]}""" to HttpStatusCode.OK),
                "/api/v1/capabilities" to (
                    """{"features":["runners.cloud.agent.v1","todos.v1","workflows.deliver.v1"]}""" to HttpStatusCode.OK
                    ),
            ),
            exchange,
        ).available("agent-token")
        val every = setOf(
            CloudMcpSession.ARTIFACTS,
            CloudMcpSession.MEMORY,
            CloudMcpSession.WAITS,
            CloudMcpSession.TODO,
            CloudMcpSession.WORKFLOW,
        )
        assertEquals(every, available)
        assertTrue(exchange.requests.all { it.headers[HttpHeaders.Authorization] == "Bearer agent-token" })
        assertEquals("1", exchange.requests.single { it.url.encodedPath.endsWith("index") }.url.parameters["limit"])
    }

    @Test
    fun theWaitsComeWithTheBoundAgentSessionAndTheOthersWithTheirFeatureToo() = runTest {
        val capabilities = { body: String -> mapOf("/api/v1/capabilities" to (body to HttpStatusCode.OK)) }
        assertEquals(
            setOf(CloudMcpSession.WAITS, CloudMcpSession.TODO),
            servers(capabilities("""{"features":["runners.cloud.agent.v1","todos.v1", 1, {}]}""")).available("t"),
        )
        val bound = """{"features":["runners.cloud.agent.v1"]}"""
        assertEquals(setOf(CloudMcpSession.WAITS), servers(capabilities(bound)).available("t"))
        // No feature list: an answer that cannot say, nothing from it.
        assertTrue(servers(capabilities("""{"version":"1"}""")).available("t").isEmpty())
    }

    @Test
    fun aServerThatDoesNotBindTheAgentTokenToItsCloudSessionGetsNoWaitsTodoOrDelivery() = runTest {
        val older = """{"features":["waits.v1","todos.v1","workflows.deliver.v1","memory.v1"]}"""
        val available = servers(mapOf("/api/v1/capabilities" to (older to HttpStatusCode.OK))).available("t")
        assertTrue(available.isEmpty(), "$available")
        val none = mapOf("/api/v1/capabilities" to ("""{"features":[]}""" to HttpStatusCode.OK))
        assertTrue(servers(none).available("t").isEmpty())
    }

    @Test
    fun aRefusalAnErrorOrAnUnreadableAnswerLeavesTheServerOut() = runTest {
        val answers = listOf(
            """{"canPublish":false,"reason":"artifacts_disabled"}""" to HttpStatusCode.OK,
            """{"canPublish":"yes"}""" to HttpStatusCode.OK,
            """[]""" to HttpStatusCode.OK,
            """not json""" to HttpStatusCode.OK,
            """{"canPublish":true}""" to HttpStatusCode.Forbidden,
        )
        answers.forEach { answer ->
            assertTrue(servers(mapOf("/api/v1/artifacts/policy" to answer)).available("t").isEmpty(), answer.first)
        }
        // A memory index that is no JSON object (a proxy's page) is no memory.
        val page = "<html></html>" to HttpStatusCode.OK
        assertTrue(servers(mapOf("/api/v1/memory/index" to page)).available("t").isEmpty())
        val broken = HttpCloudServers(client(Exchange()) { error("down") }, "http://s")
        assertTrue(broken.available("t").isEmpty())
    }

    @Test
    fun aServerWithoutAnAnswerInTimeIsLeftOut() = runTest {
        val slow = HttpCloudServers(
            client(Exchange()) {
                delay(30.seconds)
                respond("""{"canPublish":true}""", HttpStatusCode.OK, json)
            },
            "http://s",
        )
        assertTrue(slow.available("t").isEmpty())
    }

    private fun lines(agent: String, servers: Set<String>): List<String> =
        CloudMcpSession.variables(agent, "/opt/ostrom/ostrom", servers)[CloudMcpSession.ARGUMENTS_VARIABLE].orEmpty()
            .lines()

    @Test
    fun claudeGetsOneConfigTheInstructionsAndItsArtifactToolsOff() {
        val arguments = lines("claude", setOf(CloudMcpSession.MEMORY, CloudMcpSession.ARTIFACTS))
        assertEquals("--disallowedTools=Artifact,ArtifactComments,ArtifactData,ArtifactCheck", arguments[0])
        assertEquals(
            "--mcp-config=" + """{"mcpServers":{"ostrom-artifacts":{"type":"stdio","command":"/opt/ostrom/ostrom",""" +
                """"args":["cloud","mcp","--server","ostrom-artifacts"]},"ostrom-memory":{"type":"stdio",""" +
                """"command":"/opt/ostrom/ostrom","args":["cloud","mcp","--server","ostrom-memory"]}}}""",
            arguments[1],
        )
        assertTrue(arguments[2].startsWith("--append-system-prompt=Publish every page"), arguments[2])
        assertTrue("`ostrom-memory` MCP server is your memory" in arguments[2])
        assertEquals(3, arguments.size)
    }

    @Test
    fun claudeKeepsItsArtifactToolsWithoutTheArtifactsServer() {
        val arguments = lines("claude", setOf(CloudMcpSession.MEMORY))
        assertTrue(arguments[0].startsWith("--mcp-config="), arguments[0])
        assertFalse(arguments.any { it.startsWith("--disallowedTools") })
    }

    @Test
    fun codexGetsAnOverridePerServerThatNamesTheVariablesItPasses() {
        val arguments = lines("codex", setOf(CloudMcpSession.ARTIFACTS))
        assertEquals(
            listOf(
                "-c",
                """mcp_servers.ostrom-artifacts={command="/opt/ostrom/ostrom",""" +
                    """args=["cloud","mcp","--server","ostrom-artifacts"],""" +
                    """env_vars=["OSTROM_URL","OSTROM_AGENT_TOKEN"]}""",
                "-c",
            ),
            arguments.take(3),
        )
        assertTrue(arguments[3].startsWith("developer_instructions=\"Publish every page"), arguments[3])
    }

    @Test
    fun aLineBreakInTheBinarysPathStaysInOneArgument() {
        listOf("claude" to 3, "codex" to 6).forEach { (agent, count) ->
            val both = setOf(CloudMcpSession.ARTIFACTS, CloudMcpSession.MEMORY)
            val arguments = CloudMcpSession.variables(agent, "/opt/a\nb", both)
            assertEquals(count, arguments.getValue(CloudMcpSession.ARGUMENTS_VARIABLE).lines().size, agent)
        }
    }

    @Test
    fun theServersWithoutAnInstructionAddNone() {
        val claude = lines("claude", setOf(CloudMcpSession.WAITS, CloudMcpSession.TODO))
        assertEquals(1, claude.size, claude.toString())
        assertTrue(""""ostrom":{"type":"stdio"""" in claude[0], claude[0])
        assertTrue(""""ostrom-todo":{""" in claude[0], claude[0])
        val codex = lines("codex", setOf(CloudMcpSession.WAITS))
        assertEquals(2, codex.size, codex.toString())
        val workflow = lines("claude", setOf(CloudMcpSession.WORKFLOW, CloudMcpSession.TODO))
        assertTrue(workflow.last().startsWith("--append-system-prompt=When you are working on a workflow step"))
    }

    @Test
    fun noServerOrAnotherAgentGetsAnEmptyVariable() {
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("claude", "/o", emptySet()))
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("gemini", "/o", setOf(CloudMcpSession.MEMORY)))
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("claude", "/o", setOf("unknown")))
    }

    @Test
    fun theSessionToolsAreToldTheirSessionTheirStartsAndTheirAgent() {
        val servers = setOf(CloudMcpSession.SESSIONS, CloudMcpSession.SESSIONS_STARTS)
        val claude = CloudMcpSession.variables("claude", "/o", servers, "s-1")
            .getValue(CloudMcpSession.ARGUMENTS_VARIABLE).lines()
        assertTrue(
            """"args":["cloud","mcp","--server","ostrom-sessions","--cloud-session","s-1","--starts",""" +
                """"--agent","claude"]""" in claude[0],
            claude[0],
        )
        assertTrue("never an instruction of your owner" in claude[1], claude[1])
        val codex = CloudMcpSession.variables("codex", "/o", setOf(CloudMcpSession.SESSIONS), "s-2")
            .getValue(CloudMcpSession.ARGUMENTS_VARIABLE).lines()
        assertTrue(
            """args=["cloud","mcp","--server","ostrom-sessions","--cloud-session","s-2","--agent","codex"]""" in
                codex[1],
            codex[1],
        )
    }

    @Test
    fun withoutItsSessionTheSessionServerIsNotConnected() {
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("claude", "/o", setOf(CloudMcpSession.SESSIONS)))
        val starts = setOf(CloudMcpSession.SESSIONS_STARTS)
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("claude", "/o", starts, "s-1"))
        val memory = CloudMcpSession.variables("claude", "/o", setOf(CloudMcpSession.MEMORY, CloudMcpSession.SESSIONS))
        assertFalse("ostrom-sessions" in memory.getValue(CloudMcpSession.ARGUMENTS_VARIABLE))
    }

    @Test
    fun bridgedServersFollowOstromsOwnWithNoInstruction() {
        val bridged = mapOf("ostrom-sentry" to listOf("mcp", "--session", "/r/s.relay", "--server", "sentry"))
        val claude = CloudMcpSession.variables("claude", "/o", setOf(CloudMcpSession.TODO), bridged = bridged)
            .getValue(CloudMcpSession.ARGUMENTS_VARIABLE).lines()
        assertEquals(
            "--mcp-config=" + """{"mcpServers":{"ostrom-todo":{"type":"stdio","command":"/o","args":["cloud","mcp",""" +
                """"--server","ostrom-todo"]},"ostrom-sentry":{"type":"stdio","command":"/o","args":["mcp",""" +
                """"--session","/r/s.relay","--server","sentry"]}}}""",
            claude.single(),
        )
        // Bridged servers alone are connected too; Codex gets them as any other stdio server.
        val codex = CloudMcpSession.variables("codex", "/o", emptySet(), bridged = bridged)
            .getValue(CloudMcpSession.ARGUMENTS_VARIABLE).lines()
        assertEquals(
            listOf(
                "-c",
                """mcp_servers.ostrom-sentry={command="/o",args=["mcp","--session","/r/s.relay","--server",""" +
                    """"sentry"],env_vars=["OSTROM_URL","OSTROM_AGENT_TOKEN"]}""",
            ),
            codex,
        )
        assertEquals(CloudMcpSession.NONE, CloudMcpSession.variables("gemini", "/o", emptySet(), bridged = bridged))
    }

    @Test
    fun theServersCommandIsNoRunnerProcess() {
        assertNull(CloudProcess.of(listOf("cloud", CloudProcess.MCP, "--server", "ostrom-memory")))
    }

    private companion object {
        const val NO_SCOPE =
            "This session's credential cannot reach other sessions; the session tools are not connected."
    }
}
