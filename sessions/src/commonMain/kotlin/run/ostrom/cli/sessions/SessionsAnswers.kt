// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A directory entry as `list_sessions` shows it, [own] marked `thisSession`. */
internal fun sessionOf(entry: DirectoryEntry, own: String) = buildJsonObject {
    put("id", entry.id)
    put("name", entry.name)
    putJsonObject("owner") {
        put("id", entry.ownerId)
        entry.ownerLogin?.let { put("login", it) }
    }
    put("createdAt", entry.createdAt)
    if (entry.id == own) put("thisSession", true)
}

/** Why `list_sessions` shows nothing. */
internal fun emptyNote(queried: Boolean, pages: Int, more: Boolean): String = when {
    !queried -> "No running or paused session matches."
    more -> "No session name has these words in the $pages page(s) read; pass nextCursor to read further."
    else -> "No session name has these words in the $pages page(s) read."
}

/** A device as `list_devices` shows it: whether it is online, the sessions it hosts, the folders it publishes. */
internal fun deviceOf(device: JsonObject) = buildJsonObject {
    device.text("id")?.let { put("id", it) }
    device.text("name")?.let { put("name", it) }
    device.text("platform")?.let { put("platform", it) }
    put("online", device.child("daemon")?.get("online").isTrue())
    device.child("sessions")?.let { hosted ->
        putJsonObject("sessions") {
            put("running", hosted.number("running") ?: 0)
            put("paused", hosted.number("paused") ?: 0)
        }
    }
    putJsonArray("folders") {
        (device["folders"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { folder ->
            add(
                buildJsonObject {
                    folder.text("id")?.let { put("id", it) }
                    (folder.text("label") ?: folder.text("name"))?.let { put("name", it) }
                },
            )
        }
    }
    if (device["current"].isTrue()) put("thisDevice", true)
}

/**
 * The body of `POST /api/v1/cloud/sessions` for `start_session`'s [arguments] (a remote session), its agent
 * [default] when the agent names none.
 */
internal fun startRequest(arguments: JsonObject, default: String?): JsonObject {
    val name = arguments.required("name").also { if (it.length > MAX_NAME) usage("name is at most 200 characters.") }
    val message = arguments.required("message")
    val agent = agentOf(arguments, default)
    val mode = arguments.text("permissionMode")
        ?.also { if (it !in MODES) usage("permissionMode is ask or bypass.") }
    val folder = arguments.text("folder")
        ?.also { if (it.length > MAX_FOLDER) usage("folder is a folder id from list_devices.") }
    return buildJsonObject {
        put("agent", agent)
        put("name", name)
        put("kind", REMOTE)
        put("prompt", message)
        arguments.text("model")?.let { put("model", it) }
        mode?.let { put("permissionMode", it) }
        arguments.text("device")?.let { put("deviceId", idOf(it, "device")) }
        folder?.let { put("folderId", it) }
    }
}

/** The agent `start_session` names, else [default], else the usage error that asks for one. */
private fun agentOf(arguments: JsonObject, default: String?): String = arguments.text("agent")
    ?.also { if (it !in SessionsOptions.AGENTS) usage("agent is claude or codex.") }
    ?: default ?: usage("agent is required here: claude or codex.")

/** What `start_session` says of Ostrom's [answer]: a start waiting for the owner's approval, or the session started. */
internal fun started(answer: JsonObject): String {
    val waitId = answer.text("waitId")
    return if (waitId != null && answer.text("status") == AWAITING_APPROVAL) {
        buildJsonObject {
            put("waitId", waitId)
            put(
                "note",
                "Your owner is asked to approve this start. Their answer wakes you with what was started; end " +
                    "your turn now if you have nothing else to do.",
            )
        }.toString()
    } else {
        buildJsonObject {
            putJsonObject("session") {
                answer.text("id")?.let { put("id", it) }
                answer.text("name")?.let { put("name", it) }
            }
            put("note", "Started: your owner approves this session's actions in advance. Write to it with " +
                "send_message.")
        }.toString()
    }
}

/** [value], a session or device id, or the usage error about [name]. */
internal fun idOf(value: String, name: String): String =
    value.also { if (!SessionsOptions.SESSION_ID.matches(it)) usage("$name is not an id.") }

/** The usage error said to the agent. */
internal fun usage(message: String): Nothing = throw SessionsUsageException(message)

/** The whole number [name], or null when absent or not one. */
internal fun JsonObject.number(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

/** The string [name], or the usage error that says it is required. */
internal fun JsonObject.required(name: String): String = text(name) ?: usage("$name is required.")

private const val MAX_NAME = 200
private const val MAX_FOLDER = 128
private const val REMOTE = "remote"

/** ostrom-core's `CloudSessionStarts.AWAITING_APPROVAL`. */
private const val AWAITING_APPROVAL = "awaiting_approval"

/** ostrom-core's `RemotePermissionModes`. */
private val MODES = setOf("ask", "bypass")
