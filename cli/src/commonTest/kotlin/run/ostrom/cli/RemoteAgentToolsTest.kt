// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import run.ostrom.cli.remote.RemoteAgentTools
import run.ostrom.cli.remote.remoteAgentTools
import run.ostrom.cli.runner.CloudMcpSession
import run.ostrom.cli.runner.conversation.AgentCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tools of a remote session's agent, as TeamCode's `HostAgentTools` (`SessionsLaunchTest`, `WaitsLaunchTest`,
 * `TodoLaunchTest`, `WorkflowLaunchTest`): which it gets, and how its command connects them.
 */
class RemoteAgentToolsTest {
    private val said = mutableListOf<String>()
    private val asked = mutableListOf<String>()
    private val own = setOf(CloudMcpSession.TODO, CloudMcpSession.WORKFLOW, CloudMcpSession.SESSIONS)

    private suspend fun tools(agent: String = "claude", binary: String? = "/opt/ostrom", team: List<String> = listOf()):
        RemoteAgentTools =
        remoteAgentTools(
            agent,
            binary,
            { own.also { asked += "own" } },
            { team.also { asked += "team" } },
            said::add,
        )

    @Test
    fun onlyClaudeCodeAndCodexGetToolsAndOnlyWithThisBinarysPath() = runTest {
        assertEquals(RemoteAgentTools.NONE, tools(agent = "gemini"))
        assertTrue(asked.isEmpty(), "Nothing asked for an agent that connects none")
        assertEquals(RemoteAgentTools.NONE, tools(binary = null))
        assertTrue(asked.isEmpty())
        assertEquals(
            listOf(
                "Ostrom's tools could not be prepared (this binary's path is unknown); the agent starts without them.",
            ),
            said,
        )
        val codex = tools(agent = "codex", team = listOf("sentry"))
        assertEquals(own, codex.servers)
        assertEquals(listOf("sentry"), codex.team)
        assertEquals(setOf("own", "team"), asked.toSet())
    }

    @Test
    fun aListThatFailsLeavesTheTeamsServersOutAndKeepsOstromsOwn() = runTest {
        val tools = remoteAgentTools("claude", "/opt/ostrom", { own }, { error("no answer") }, said::add)
        assertEquals(own, tools.servers)
        assertTrue(tools.team.isEmpty())
        assertEquals(
            listOf(
                "The team's MCP servers could not be listed (IllegalStateException); the agent starts without them.",
            ),
            said,
        )
        assertFailsWith<CancellationException> {
            remoteAgentTools("claude", "/opt/ostrom", { own }, { throw CancellationException("stopped") }, said::add)
        }
    }

    @Test
    fun theTeamsServersNeverTakeTheNameOfOstromsOwnNorOfAnother() = runTest {
        val team = listOf("sentry", "ostrom", "todo", "ostrom-memory", "a.b", "a_b", "../x", "")
        assertEquals(listOf("sentry", "a.b"), tools(team = team).team)
    }

    @Test
    fun claudeCodeGetsOstromsServersTheTeamsBridgesAndTheirHooks() = runTest {
        val tools = RemoteAgentTools(own + CloudMcpSession.SESSIONS_STARTS, listOf("sentry"))
        val mount = tools.mount("claude", "/opt/ostrom", "https://ostrom.example", "agent-token", "s-1", "/r/s-1.relay")
        assertEquals(
            mapOf("OSTROM_URL" to "https://ostrom.example", "OSTROM_AGENT_TOKEN" to "agent-token"),
            mount.environment,
        )
        val (command, variables) = mount.command("claude", AgentCommand("claude", listOf("-p")))
        val arguments = command.arguments
        assertEquals("-p", arguments[0])
        assertEquals("--settings", arguments[1])
        assertTrue("'/opt/ostrom' cloud todo-stop" in arguments[2], arguments[2])
        assertTrue("'/opt/ostrom' cloud workflow-stop" in arguments[2], arguments[2])
        val config = arguments.single { it.startsWith("--mcp-config=") }
        assertTrue(""""ostrom-todo":{"type":"stdio","command":"/opt/ostrom"""" in config, config)
        assertTrue(
            """"args":["cloud","mcp","--server","ostrom-sessions","--cloud-session","s-1","--starts",""" +
                """"--agent","claude"]""" in config,
            config,
        )
        assertTrue(
            """"ostrom-sentry":{"type":"stdio","command":"/opt/ostrom","args":["mcp","--session","/r/s-1.relay",""" +
                """"--server","sentry"]}""" in config,
            config,
        )
        assertTrue(arguments.last().startsWith("--append-system-prompt="), arguments.last())
        assertEquals("1", variables["CLAUDE_CODE_FORWARD_SUBAGENT_TEXT"])
    }

    @Test
    fun withoutTheRelayTheTeamsServersAreLeftOutAndWithoutToolsNothingChanges() = runTest {
        val team = RemoteAgentTools(emptySet(), listOf("sentry"))
        val unrelayed = team.mount("codex", "/opt/ostrom", "https://o", "t", "s-1", relaySettings = null)
        assertTrue(unrelayed.environment.isEmpty(), "No token without Ostrom's own servers")
        val base = AgentCommand("codex", listOf("app-server"))
        assertEquals(base, unrelayed.command("codex", base).first)
        val bridged = team.mount("codex", "/opt/ostrom", "https://o", "t", "s-1", "/r/s-1.relay")
        val arguments = bridged.command("codex", base).first.arguments
        assertEquals("-c", arguments[1])
        assertTrue(arguments[2].startsWith("mcp_servers.ostrom-sentry={"), arguments[2])
        assertFalse(arguments.any { it == "--settings" }, "Codex gets no hooks' settings")
        val none = RemoteAgentTools.NONE.mount("claude", "", "https://o", "t", "s-1", null)
        val bare = AgentCommand("claude", emptyList())
        assertEquals(bare, none.command("claude", bare).first)
    }
}
