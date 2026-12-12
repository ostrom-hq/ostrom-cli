// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.launcher

import kotlinx.coroutines.test.runTest
import run.ostrom.cli.launcher.adapters.SessionLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A launch connects `ostrom-sessions` only with its local session, when the server serves the session tools
 * (`sessions.mcp.v1`) and the launch's agent token reads the organization's directory.
 */
class SessionsLaunchTest : AgentLaunchKit() {
    private fun serve(vararg features: String, directory: Pair<Int, String> = 200 to """{"items":[]}""") {
        serveALaunch()
        server["GET ${Routes.POLICY}?agent=codex&dev=alice"] = 200 to """{"allowed":true}"""
        server["GET ${Routes.CAPABILITIES}"] = 200 to
            """{"apiVersion":1,"serverVersion":"1.4.0","features":[${features.joinToString(",") { "\"$it\"" }}]}"""
        server["POST $SESSIONS"] = 202 to cloudJson("cs1", "status" to "creating")
        server["POST $SESSIONS/cs1/host"] = 200 to """{"orgId":"o1","epoch":1,"session":${cloudJson("cs1")}}"""
        server["POST /api/v1/cloud/runner/heartbeat"] = 200 to """{"instruction":"run","state":"running"}"""
        server["DELETE $SESSIONS/cs1"] = 200 to cloudJson("cs1", "status" to "terminated")
        server["GET $PROBE"] = directory
    }

    private fun servers() = filesWhileRunning[join(temporary, "mcp.json")].orEmpty()

    @Test
    fun claudeGetsTheSessionToolsOfItsLocalSessionWithTheirStarts() = runTest {
        serve(RUNNERS_CLOUD_LOCAL, SESSIONS_MCP, RUNNERS_CLOUD_START_REQUESTS)
        assertEquals(3, start())
        val probe = server.sent("GET $PROBE").single()
        assertEquals("agent-token", probe.token)
        val mcp = servers().filterNot { it.isWhitespace() }
        assertTrue("\"ostrom-sessions\"" in mcp, mcp)
        assertTrue(""""--server","ostrom-sessions","--cloud-session","cs1","--starts","--agent","claude"""" in mcp, mcp)
        assertTrue(relaySettings.single().sessions)
        val order = server.requests.map { "${it.method} ${it.path}" }
        assertTrue(order.indexOf("GET $PROBE") > order.indexOf("POST $SESSIONS"), order.toString())
    }

    @Test
    fun codexReadsItsMessagesWithListMessages() = runTest {
        serve(RUNNERS_CLOUD_LOCAL, SESSIONS_MCP)
        start(agent = Agent.CODEX)
        val told = commands.last().joinToString(" ")
        assertTrue("mcp_servers.ostrom-sessions=" in told, told)
        assertTrue(""""--cloud-session","cs1","--inbox","--agent","codex"""" in told, told)
        assertFalse("--starts" in told, told)
        assertTrue("call `list_messages` of `ostrom-sessions`" in told, told)
        assertTrue(SessionLayout.SESSIONS_INSTRUCTIONS.substringBefore(" Starting") in told, told)
    }

    @Test
    fun aCredentialWithoutTheSessionScopeIsSaidAndGetsNoTools() = runTest {
        val scope = 403 to """{"error":{"type":"credential_scope","message":"missing scope"}}"""
        serve(RUNNERS_CLOUD_LOCAL, SESSIONS_MCP, directory = scope)
        start()
        assertTrue(
            "ostrom: This session's credential cannot reach other sessions; the session tools are not connected." in
                said,
            said.toString(),
        )
        assertFalse("ostrom-sessions" in servers(), servers())
        assertFalse(relaySettings.single().sessions)
        said.clear()
        relaySettings.clear()
        serve(RUNNERS_CLOUD_LOCAL, SESSIONS_MCP, directory = 500 to "{}")
        start()
        assertTrue(said.none { "cannot reach other sessions" in it }, said.toString())
        assertFalse("ostrom-sessions" in servers(), servers())
    }

    @Test
    fun withoutALocalSessionOrTheFeatureTheDirectoryIsNotAsked() = runTest {
        serve(SESSIONS_MCP)
        start()
        serve(RUNNERS_CLOUD_LOCAL)
        start()
        assertEquals(emptyList(), server.sent("GET $PROBE"))
        assertFalse("ostrom-sessions" in servers(), servers())
        assertTrue(relaySettings.none { it.sessions })
    }

    private companion object {
        const val SESSIONS = "/api/v1/cloud/sessions"
        const val PROBE = "$SESSIONS?scope=org&limit=1"
    }
}
