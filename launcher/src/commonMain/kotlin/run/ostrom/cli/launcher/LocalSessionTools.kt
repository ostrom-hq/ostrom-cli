// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.launcher

import run.ostrom.cli.launcher.adapters.SessionsServer

/**
 * `ostrom-sessions` for a launch whose local session opened ([LocalSession]), when the server serves the session tools
 * ([sessions], `sessions.mcp.v1`) and the launch's agent token reads the organization's directory
 * (`GET /api/v1/cloud/sessions?scope=org&limit=1`, which changes nothing): TeamCode's `sessionsUsable`. A token from
 * before the `sessions:session` scope gets `403 credential_scope`, which is said, and the agent is not offered tools
 * that would always be refused; any other failure leaves them out too.
 *
 * @param sessions The server serves the session tools.
 * @param starts The server starts sessions from a session: `start_session` is offered.
 * @param agent The agent: Codex, which runs no Stop hook, reads its messages with `list_messages`.
 *
 * @return The server's options, or null.
 */
@Suppress("LongParameterList") // the launch's facts, one each
internal suspend fun localSessionTools(
    server: ServerJson,
    agentToken: String,
    local: LocalSession,
    sessions: Boolean,
    starts: Boolean,
    agent: Agent,
    say: (String) -> Unit,
): SessionsServer? {
    val answer = if (sessions) server.get(DIRECTORY_PROBE, agentToken, PROBE_MILLIS) else null
    if (answer is ServerAnswer.Failed && answer.type == CREDENTIAL_SCOPE) {
        say("ostrom: This session's credential cannot reach other sessions; the session tools are not connected.")
    }
    return SessionsServer(local.sessionId, starts, inbox = agent == Agent.CODEX, agent = agent.command)
        .takeIf { answer is ServerAnswer.Ok }
}

private const val DIRECTORY_PROBE = "/api/v1/cloud/sessions?scope=org&limit=1"
private const val CREDENTIAL_SCOPE = "credential_scope"
private const val PROBE_MILLIS = 5_000L
