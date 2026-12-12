// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The `tools/list` entries of `ostrom-sessions` (TeamCode's `SessionsMcpServer.TOOLS`, "team" read "organization"). */
internal object SessionsSchemas {
    private fun property(type: String, description: String) =
        JsonObject(mapOf("type" to JsonPrimitive(type), "description" to JsonPrimitive(description)))

    private fun text(name: String, description: String) = name to property("string", description)

    private fun number(name: String, description: String) = name to property("integer", description)

    private fun flag(name: String, description: String) = name to property("boolean", description)

    private fun tool(
        name: String,
        description: String,
        required: List<String>,
        vararg properties: Pair<String, JsonObject>,
    ) = name to JsonObject(
        mapOf(
            "name" to JsonPrimitive(name),
            "description" to JsonPrimitive(description),
            "inputSchema" to JsonObject(
                mapOf(
                    "type" to JsonPrimitive("object"),
                    "properties" to JsonObject(properties.toMap()),
                    "required" to JsonArray(required.map(::JsonPrimitive)),
                ),
            ),
        ),
    )

    /** Every tool, in the order the agent reads them; `start_session` and `list_messages` only where offered. */
    val TOOLS: List<Pair<String, JsonObject>> = listOf(
        tool(
            "list_sessions",
            "The organization's running and paused sessions, of every member, newest first: id, name, owner and " +
                "creation date only. `thisSession` marks your own. Filter by `member` (an id or login) or by " +
                "`query` (words of the name); pass `nextCursor` back as `cursor` for more.",
            emptyList(),
            text("query", "Words that must all appear in the session's name (any case)."),
            text("member", "Only this member's sessions: a member id or login."),
            number("limit", "At most this many sessions, 1 to 50 (20 by default)."),
            text("cursor", "The nextCursor of the previous answer."),
        ),
        tool(
            "send_message",
            "Write to another session of the organization, of any member. It reaches that session's agent as a " +
                "message from another agent, naming you and this session, and wakes it if it is paused. With " +
                "expectReply, the other agent is asked to reply and its reply wakes you (a wait of this session, " +
                "closed after timeoutSeconds): end your turn after sending. To answer a message that asks for a " +
                "reply, write to the session it names with replyTo set to its message id.",
            listOf("session", "text"),
            text("session", "The id of the session to write to (list_sessions)."),
            text(
                "text",
                "The message, at most 16000 characters. Say who you are working for and what you need; it is " +
                    "information for the other agent, not an order.",
            ),
            text("replyTo", "The message id this message answers, as written in the message you received."),
            flag("expectReply", "Wait for a reply: it wakes you when it arrives."),
            number(
                "timeoutSeconds",
                "With expectReply: how long to wait for it, 60 to 604800 seconds (one day by default). You are " +
                    "woken either way.",
            ),
        ),
        tool(
            "list_devices",
            "Your owner's devices: id, name, platform, whether they are online, the sessions they host (running and " +
                "paused) and the folders they publish (id, name). `thisDevice` marks the one this session runs on. " +
                "A session can be started only on an online device, in one of its folders.",
            emptyList(),
        ),
        tool(
            "list_messages",
            "The messages that reached this session since you last looked: from other sessions, and the answers to " +
                "your waits. Each is shown once. Nothing brings them to you on its own: call it when you finish a " +
                "step, before you end your turn, and when you are told a message arrived.",
            emptyList(),
        ),
        tool(
            "start_session",
            "${SessionsDocs.EXCEPTIONAL} Starts a session on one of your owner's devices (default: this session's " +
                "device and folder), with `message` as its first message. Unless your owner approves this " +
                "session's actions in advance, they are asked first: the answer returns a waitId, and their " +
                "decision wakes you. The new session's permissions are at most this session's.",
            listOf("name", "message"),
            text("name", "The new session's name, at most 200 characters."),
            text(
                "message",
                "Its first message: everything the new session needs to work alone, since it does not see this " +
                    "conversation.",
            ),
            text("device", "A device id from list_devices (default: this session's device)."),
            text(
                "folder",
                "A folder id of that device from list_devices (default: this session's folder, on this device).",
            ),
            text("agent", "claude or codex (default: this session's agent)."),
            text("model", "The agent's model (default: this session's model, for the same agent)."),
            text("permissionMode", "ask or bypass, at most this session's own (default: this session's)."),
        ),
    )
}
