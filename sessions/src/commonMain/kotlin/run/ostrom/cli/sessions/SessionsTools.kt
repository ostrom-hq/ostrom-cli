// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import run.ostrom.cli.mcp.McpDispatcher
import run.ostrom.cli.mcp.McpTool
import kotlin.uuid.Uuid

/** The agent's arguments cannot be used as they are: said to the agent, who fixes them. */
class SessionsUsageException(override val message: String) : Exception(message)

/**
 * The tools of `ostrom-sessions` (TeamCode's `SessionsMcpServer`, 992cfacc and 2f334a28): the agent of session
 * [SessionsOptions.sessionId] finds the organization's other sessions, writes to them, lists its owner's devices and
 * asks to start a session on one; a local Codex run reads its messages. The calls go through the launch's local
 * relay, which adds the launch's agent token and relays these calls only (or straight to the server in a cloud
 * session); who may do what is Ostrom's decision.
 *
 * @param api The routes.
 * @param options What the server was started with: `start_session` only with [SessionsOptions.starts],
 *   `list_messages` only with [SessionsOptions.inbox].
 * @param newKey Makes the `Idempotency-Key` of each start and the `clientMessageId` of each message.
 */
class SessionsTools(
    private val api: SessionsApi,
    private val options: SessionsOptions,
    private val newKey: () -> String = { Uuid.random().toString() },
) {
    /** The MCP server: its tools, its name and its instructions. */
    fun dispatcher(version: String): McpDispatcher {
        val instructions = SessionsDocs.INSTRUCTIONS + if (options.inbox) "\n" + SessionsDocs.INBOX else ""
        return McpDispatcher(version, tools(), SessionsDocs.LABEL, instructions)
    }

    /** The tools offered, in the order the agent reads them. */
    fun tools(): List<McpTool> = SessionsSchemas.TOOLS.filter { (name, _) ->
        when (name) {
            START -> options.starts
            LIST_MESSAGES -> options.inbox
            else -> true
        }
    }.map { (tool, schema) ->
        object : McpTool {
            override val name = tool
            override val definition = schema

            override fun call(arguments: JsonObject): JsonObject = result(answer(tool, arguments))
        }
    }

    private fun answer(name: String, arguments: JsonObject): Pair<String, Boolean> = try {
        when (name) {
            "list_sessions" -> listSessions(arguments)
            "send_message" -> send(arguments)
            "list_devices" -> listDevices()
            LIST_MESSAGES -> listMessages()
            else -> start(arguments)
        } to false
    } catch (e: SessionsApiException) {
        listOfNotNull("Ostrom refused: ${e.message} (${e.code}).", hint(e.code)).joinToString(" ") to true
    } catch (e: SessionsUsageException) {
        e.message to true
    }

    /**
     * The organization's sessions, newest first. With a query (words of a name) the pages are read until `limit`
     * match, at most [DirectoryRead.MAX_PAGES] of them; the cursor then continues after the last session read,
     * matching or not.
     */
    private fun listSessions(arguments: JsonObject): String {
        val limit = (arguments.number("limit") ?: PAGE)
            .also { if (it !in 1..DirectoryRead.MAX_LIMIT) usage("limit is 1 to 50.") }
        val member = arguments.text("member")
            ?.also { if (it.length > MAX_MEMBER) usage("member is a member id or login.") }
        val query = arguments.text("query").orEmpty().lowercase().split(' ').filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
        val cursor = arguments.text("cursor")?.let { idOf(it, "cursor") }
        val read = DirectoryRead.of(api, member, cursor, limit, query)
        return buildJsonObject {
            putJsonArray("sessions") {
                read.found.forEach { entry -> add(sessionOf(entry, options.sessionId)) }
            }
            read.cursor?.let { put("nextCursor", it) }
            if (read.found.isEmpty()) put("note", emptyNote(query != null, read.pages, read.cursor != null))
        }.toString()
    }

    private fun send(arguments: JsonObject): String {
        val target = idOf(arguments.required("session"), "session")
        if (target == options.sessionId) {
            usage("That is this session: write to another one (list_sessions gives their ids).")
        }
        val text = arguments.required("text")
        val request = buildJsonObject {
            put("text", text)
            arguments.text("replyTo")?.let { put("replyTo", idOf(it, "replyTo")) }
            put("expectReply", arguments["expectReply"].isTrue())
            arguments.number("timeoutSeconds")?.let { put("timeoutSeconds", it) }
            put("clientMessageId", newKey())
        }
        val sent = api.send(target, request)
        val waitId = sent.text("waitId")
        val repliedTo = sent.text("repliedTo")
        return buildJsonObject {
            sent.text("messageId")?.let { put("messageId", it) }
            waitId?.let { put("waitId", it) }
            repliedTo?.let { put("repliedTo", it) }
            put(
                "note",
                when {
                    waitId != null -> "Sent. Its reply wakes you as a message; if you have nothing else to do, end " +
                        "your turn now."
                    sent["replyClosed"].isTrue() -> "Sent, but the question it answers had already closed (timed " +
                        "out or withdrawn): it arrives as an ordinary message."
                    repliedTo != null -> "Sent as the reply to $repliedTo."
                    else -> "Sent. No reply is expected."
                },
            )
        }.toString()
    }

    private fun listDevices(): String {
        val devices = api.devices()
        return buildJsonObject {
            putJsonArray("devices") {
                devices.forEach { device -> add(deviceOf(device)) }
            }
            if (devices.isEmpty()) put("note", "Your owner has no device; a session cannot be started on one.")
        }.toString()
    }

    /**
     * What was queued for this session (messages from other sessions, a wait's answer), handed over once: the same
     * read as the Stop hook of a local Claude Code run, which never waits.
     */
    private fun listMessages(): String {
        val messages = api.inbox()
        return if (messages.isEmpty()) "No new message." else messages.joinToString("\n\n---\n\n")
    }

    private fun start(arguments: JsonObject): String =
        started(api.start(startRequest(arguments, options.agent), newKey()))

    private companion object {
        const val START = "start_session"
        const val LIST_MESSAGES = "list_messages"
        const val PAGE = 20
        const val MAX_MEMBER = 64

        /** Ostrom's refusals, each with what to do about it. */
        fun hint(code: String): String? = when (code) {
            "credential_scope" -> "This session's credential cannot do this; carry on without it."
            "invalid_target" -> "A session does not write to itself."
            "invalid_reply" -> "replyTo must be the message id of a question that session sent to this one and " +
                "still waits for."
            "session_ended" -> "That session has ended; list_sessions shows the ones still running or paused."
            "session_transferring" -> "That session is changing owner: write to it again in a minute."
            "recipient_unavailable" -> "That session's owner is no longer an active member: nothing reaches it."
            "agent_message_rate_limit" -> "This session has sent many messages this hour: wait before writing again."
            "invalid_device", "device_offline", "daemon_offline" ->
                "list_devices shows your owner's devices and which are online."
            "invalid_folder" -> "Pass a folder id from list_devices, one the device publishes."
            "permission_mode_above_parent" -> "A session starts sessions with at most its own permissions: use ask."
            "not_found" -> "list_sessions and list_devices give the ids that exist."
            else -> null
        }

        /** The MCP `CallToolResult` of a tool's text, an error when [answer]'s second is true. */
        fun result(answer: Pair<String, Boolean>) = JsonObject(
            mapOf(
                "content" to JsonArray(
                    listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(answer.first)))),
                ),
                "isError" to JsonPrimitive(answer.second),
            ),
        )
    }
}
