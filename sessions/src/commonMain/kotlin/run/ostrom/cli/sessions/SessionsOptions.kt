// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

/**
 * What the `ostrom-sessions` server is started with (TeamCode's `teamcode mcp sessions --session --starts --inbox`).
 *
 * @property sessionId The cloud session the agent runs in: its own entry in the directory, never a recipient.
 * @property starts The server lets a session start sessions (`runners.cloud.startrequests.v1`): `start_session`.
 * @property inbox Nothing hands the agent its messages (a local Codex run): `list_messages`.
 * @property agent This session's agent, the default agent of a session it starts (`claude` or `codex`).
 */
data class SessionsOptions(
    val sessionId: String,
    val starts: Boolean = false,
    val inbox: Boolean = false,
    val agent: String? = null,
) {
    init {
        require(SESSION_ID.matches(sessionId)) { "Invalid session." }
        require(agent == null || agent in AGENTS) { "Invalid agent." }
    }

    /** The arguments that give these options to the server, after its own command. */
    val arguments: List<String>
        get() = listOf(SESSION, sessionId) + listOfNotNull(STARTS.takeIf { starts }, INBOX.takeIf { inbox }) +
            agent?.let { listOf(AGENT, it) }.orEmpty()

    /** The options' names and how to read them. */
    companion object {
        /** The cloud session. */
        const val SESSION = "--cloud-session"

        /** `start_session` is offered. */
        const val STARTS = "--starts"

        /** `list_messages` is offered. */
        const val INBOX = "--inbox"

        /** The default agent of a session started. */
        const val AGENT = "--agent"

        /** A session's id as the tools accept it (a UUID is one). */
        val SESSION_ID = Regex("[a-zA-Z0-9-]{1,36}")

        /** The agents a session started this way runs. */
        val AGENTS = setOf("claude", "codex")

        /**
         * The options among [arguments] (others are left to their own reader), or null when the session is missing or
         * invalid, or the agent is not one of [AGENTS].
         */
        fun of(arguments: List<String>): SessionsOptions? {
            fun value(name: String) = arguments.zipWithNext().firstOrNull { it.first == name }?.second
            val session = value(SESSION)?.takeIf { SESSION_ID.matches(it) }
            val agent = value(AGENT)
            val known = agent == null || agent in AGENTS
            return session?.takeIf { known }
                ?.let { SessionsOptions(it, STARTS in arguments, INBOX in arguments, agent) }
        }
    }
}
