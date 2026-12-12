// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli

import run.ostrom.cli.launcher.RUNNERS_CLOUD_START_REQUESTS
import run.ostrom.cli.launcher.SESSIONS_MCP
import run.ostrom.cli.launcher.adapters.SessionLayout
import run.ostrom.cli.launcher.adapters.SessionsServer
import run.ostrom.cli.mcp.BridgeTarget
import run.ostrom.cli.mcp.McpServerImpl
import run.ostrom.cli.runner.CloudMcpSession
import run.ostrom.cli.sessions.SessionsDocs
import run.ostrom.cli.sessions.SessionsOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The launcher and the runner depend on no other module: their names and texts of the session tools are checked
 * against the `sessions` module's. ostrom-core's `ServerFeatures` keys (core#319) are checked once the CLI is pinned
 * to a core that has them.
 */
class SessionsFeatureTest : CliKit() {
    @Test
    fun theLauncherAndTheRunnerNameTheSessionToolsAsTheSessionsModuleDoes() {
        val keys = SESSIONS_MCP to RUNNERS_CLOUD_START_REQUESTS
        assertEquals("sessions.mcp.v1" to "runners.cloud.startrequests.v1", keys)
        assertEquals(SessionsDocs.LABEL, SessionLayout.SESSIONS_SERVER)
        assertEquals(SessionsDocs.LABEL, CloudMcpSession.SESSIONS)
        assertEquals(SessionsDocs.PROMPT, SessionLayout.SESSIONS_INSTRUCTIONS)
        assertEquals(SessionsDocs.PROMPT, CloudMcpSession.SERVERS[CloudMcpSession.SESSIONS])
        assertEquals(SessionsDocs.INBOX, SessionLayout.SESSIONS_INBOX)
        val server = SessionsServer("s-1", starts = true, inbox = true, agent = "codex")
        assertEquals(SessionsOptions("s-1", starts = true, inbox = true, agent = "codex").arguments, server.arguments)
    }

    @Test
    fun theRealWiringServesTheSessionToolsHereAndRefusesThemWithoutASession() {
        val dependencies = CliDependencies.create()
        val options = listOf("--cloud-session", "s-1", "--agent", "claude")
        assertIs<McpServerImpl>(dependencies.mcpBridge(BridgeTarget(1, "t", SessionsDocs.LABEL, options)))
        val target = BridgeTarget(1, "t", SessionsDocs.LABEL)
        val refused = CliDependencies.mcpBridge(target, console, FakeEnvironment(emptyMap()))
        assertEquals(ExitCode.USAGE.code, refused.serve())
        assertTrue("needs a valid --cloud-session" in console.err, console.err.toString())
    }
}
