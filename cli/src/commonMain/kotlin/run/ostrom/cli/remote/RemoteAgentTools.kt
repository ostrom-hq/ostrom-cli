// SPDX-License-Identifier: Apache-2.0
// A failure to list the team's servers starts the agent without them; cancellation is rethrown first
// (scripts/check-conventions.py).
@file:Suppress("TooGenericExceptionCaught")

package run.ostrom.cli.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import run.ostrom.cli.capabilities.CapabilitiesRead
import run.ostrom.cli.capabilities.ServerCapabilities
import run.ostrom.cli.commands.OrgAccess
import run.ostrom.cli.launcher.Routes
import run.ostrom.cli.launcher.ServerAnswer
import run.ostrom.cli.launcher.adapters.mcpLabel
import run.ostrom.cli.launcher.flag
import run.ostrom.cli.launcher.list
import run.ostrom.cli.launcher.text
import run.ostrom.cli.runner.CloudHookSettings
import run.ostrom.cli.runner.CloudMcpSession
import run.ostrom.cli.runner.McpForwarder
import run.ostrom.cli.runner.RunnerConfig
import run.ostrom.cli.runner.conversation.AgentCommand
import run.ostrom.cli.runner.conversation.ConversationLaunch
import run.ostrom.core.api.models.ServerFeatures

/**
 * The MCP servers the agent of a remote session gets on its host (TeamCode's `HostAgentTools`): Ostrom's own, mounted
 * as in a cloud session (`ostrom cloud mcp --server <name>`, with the launch's agent token, which the server binds to
 * the session), and the organisation's, through the host's relay.
 *
 * @property servers Ostrom's own: names of [CloudMcpSession.SERVERS], with [CloudMcpSession.SESSIONS_STARTS] when the
 * session tools start sessions.
 * @property team The organisation's MCP servers the member reaches, relayed under `/mcp/<name>`.
 */
internal class RemoteAgentTools(val servers: Set<String>, val team: List<String>) {
    /**
     * What the agent starts with, these servers connected: Ostrom's own and, with [relaySettings], the organisation's
     * (`ostrom mcp --session <relaySettings> --server <name>`, a bridge to the relay), the todo's and the workflow's
     * hooks for Claude Code ([CloudHookSettings]), and the variables Ostrom's own servers and hooks call the server
     * with.
     *
     * @param agent The session's agent.
     * @param binary This `ostrom` binary.
     * @param serverUrl The server.
     * @param agentToken The launch's agent token.
     * @param sessionId The session, which the session tools are told.
     * @param relaySettings The relay's settings file, or null when the organisation's servers are not relayed.
     */
    @Suppress("LongParameterList") // the launch and where the agent finds its servers, named at the call site
    fun mount(
        agent: String,
        binary: String,
        serverUrl: String,
        agentToken: String,
        sessionId: String,
        relaySettings: String?,
    ): RemoteMount {
        val bridged = if (relaySettings == null) {
            emptyMap()
        } else {
            team.associate { mcpLabel(it) to listOf("mcp", "--session", relaySettings, "--server", it) }
        }
        val arguments = CloudMcpSession.variables(agent, binary, servers, sessionId, bridged)
        // Claude Code only: ConversationLaunch reads the settings of no other agent.
        val hooks = CloudHookSettings.claude(EMPTY_SETTINGS, binary, servers)
        val environment = if (servers.isEmpty()) {
            emptyMap()
        } else {
            mapOf(McpForwarder.URL_VARIABLE to serverUrl, McpForwarder.TOKEN_VARIABLE to agentToken)
        }
        val settings = hooks?.let { mapOf(RunnerConfig.SETTINGS_VARIABLE to it) }.orEmpty()
        return RemoteMount(environment, arguments + settings)
    }

    /** No tool. */
    companion object {
        val NONE = RemoteAgentTools(emptySet(), emptyList())
        private const val EMPTY_SETTINGS = "{}"
    }
}

/**
 * The agent's start with its tools.
 *
 * @property environment Set over the agent's environment: the server and the launch's agent token, for Ostrom's own
 * servers and hooks (`OSTROM_URL`, `OSTROM_AGENT_TOKEN`, as in a cloud session's container); none without them.
 * @param launch What [ConversationLaunch] adds to the agent's command: the servers' arguments and the hooks' settings.
 */
internal class RemoteMount(val environment: Map<String, String>, private val launch: Map<String, String>) {
    /** The agent's command, the servers' arguments and the hooks' settings added. */
    fun command(kind: String, command: AgentCommand): Pair<AgentCommand, Map<String, String?>> =
        ConversationLaunch.command(kind, command, launch)
}

/**
 * Which tools the agent of a remote session gets (TeamCode's `HostAgentTools`), both asked at once: Ostrom's own as
 * [own] answers them (a cloud session's gating, [run.ostrom.cli.runner.HttpCloudServers]: the session tools only when
 * the launch's agent token, confined to the session, reads the organisation's directory), and the organisation's as
 * [team] lists them. Only Claude Code and Codex get them, as in a cloud session; an unknown binary's path starts the
 * agent without them.
 *
 * @param agent The session's agent.
 * @param binary This `ostrom` binary, or null when its path is unknown.
 * @param own Ostrom's own servers the server answers for.
 * @param team The organisation's servers.
 * @param report Says what the agent starts without.
 */
internal suspend fun remoteAgentTools(
    agent: String,
    binary: String?,
    own: suspend () -> Set<String>,
    team: suspend () -> List<String>,
    report: (String) -> Unit,
): RemoteAgentTools {
    val connects = CloudMcpSession.connects(agent)
    if (connects && binary == null) {
        report("Ostrom's tools could not be prepared (this binary's path is unknown); the agent starts without them.")
    }
    if (!connects || binary == null) return RemoteAgentTools.NONE
    return coroutineScope {
        val servers = async { own() }
        val listed = async {
            try {
                team()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                report("The team's MCP servers could not be listed (${error::class.simpleName}); the agent starts " +
                    "without them.")
                emptyList()
            }
        }
        RemoteAgentTools(servers.await(), usable(listed.await()))
    }
}

/**
 * The organisation's MCP servers the member reaches (`GET /api/v1/mcp/servers?mine=true`, as `ostrom run` lists
 * them), on a server that relays MCP ([ServerFeatures.MCP], TeamCode's `mcp.gateway.v1`); a failure is said and the
 * agent starts without them.
 *
 * @param access The member's sign-in.
 * @param capabilities The server's capabilities, as the member's sign-in reads them.
 * @param report Says the failure.
 */
internal suspend fun teamMcpServers(
    access: OrgAccess,
    capabilities: ServerCapabilities,
    report: (String) -> Unit,
): List<String> {
    val read = capabilities.read(access.signed.serverUrl, access.signed.token)
    if (read !is CapabilitiesRead.Read || ServerFeatures.MCP !in read.capabilities.features) return emptyList()
    return when (val answer = access.server.get(Routes.MCP_MINE, access.signed.token, MCP_MILLIS)) {
        is ServerAnswer.Ok -> answer.body.list("items").filterIsInstance<JsonObject>()
            .filter { it.flag("enabled") != false }
            .mapNotNull { it.text("name") }
        is ServerAnswer.Failed -> emptyList<String>().also {
            report("The team's MCP servers could not be listed; the agent starts without them.")
        }
    }
}

/**
 * The servers the relay may carry, each once in the agent: a plain name, never one of Ostrom's own nor one whose name
 * in the agent ([mcpLabel]) is theirs or another's.
 */
private fun usable(team: List<String>): List<String> = team
    .filter { MCP_NAME.matches(it) && it !in CloudMcpSession.SERVERS && mcpLabel(it) !in CloudMcpSession.SERVERS }
    .distinctBy(::mcpLabel)

private val MCP_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
private const val MCP_MILLIS = 5_000L
