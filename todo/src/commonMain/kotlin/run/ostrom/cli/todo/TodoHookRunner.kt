// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.todo

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import run.ostrom.cli.platform.Console
import run.ostrom.cli.platform.Environment
import run.ostrom.cli.platform.LoopbackHttp
import run.ostrom.cli.platform.ProcessCapture
import run.ostrom.cli.platform.StandardInput
import run.ostrom.cli.platform.StandardInputFailure

/**
 * `ostrom hook todo-stop|todo-context`, the todo's hooks, reached from `main`'s fast path like the gate. They reach
 * Ostrom only through the launch's local relay (`OSTROM_RELAY_URL`) with the hooks' capability, read from its file
 * (`OSTROM_RELAY_TOKEN_FILE`, never from the agent's environment). They print their answer, if any, and always exit 0:
 * a failure of Ostrom never keeps the agent from stopping or starting.
 *
 * In a cloud session's container there is no relay: [direct] gives the launch's agent token and [http] reaches the
 * server itself (`ostrom cloud todo-stop|todo-context`), which binds that token to its cloud session. The hooks fail
 * open the same way, and the Stop hook is never held there (`then` null): an answer arrives as a queued message.
 *
 * @param io Where the blocking calls of the Stop hook run.
 * @param direct The agent token, read from the environment, when the hooks reach the server themselves; null under the
 * launch's relay, whose address and capability are read instead.
 */
@Suppress("LongParameterList") // the hooks' ports, each faked in its tests
class TodoHookRunner(
    private val console: Console,
    private val environment: Environment,
    private val files: FileSystem,
    private val http: LoopbackHttp,
    private val capture: ProcessCapture,
    private val io: CoroutineDispatcher,
    private val direct: (() -> String?)? = null,
) {
    /**
     * Runs the hook [kind] ([STOP] or [CONTEXT]) on the event on stdin; its exit code, 0 unless [then] says otherwise.
     * Whatever fails on the way (the read, the relay, a hook-error that fails too) prints nothing: the agent stops or
     * starts as usual. [Throwable], as the gate's runner: this is the hook process's blocking entry, no cancellation
     * can reach it.
     *
     * @param then What runs when the hook lets the agent go on (`todo-stop --wake`: the hold for a wait's answer, given
     * the same event on its stdin). The todo decides first: a stop it blocks is never held, but what is already queued
     * for the session (messages from other sessions, a late answer) goes with the todo's reason (TeamCode's
     * `TodoStop.pending`), rather than waiting for a stop that passes.
     */
    @Suppress("TooGenericExceptionCaught")
    fun run(kind: String, then: ((Console) -> Int)?): Int {
        var event: StandardInput = StandardInput.Unavailable(StandardInputFailure.ERROR)
        val answer = try {
            event = console.readStandardInput(MAX_INPUT, READ_MILLIS)
            (event as? StandardInput.Read)?.let { answer(kind, it.bytes.decodeToString(), then != null) }
        } catch (ignored: Throwable) { // not coroutine-reachable: the hook process's blocking entry, its own guard
            null
        }
        if (answer != null) {
            console.data("$answer\n")
            return 0
        }
        return then?.invoke(Replayed(console, event)) ?: 0
    }

    private fun answer(kind: String, input: String, wake: Boolean): String? {
        val port = if (direct != null) NO_PORT else relayPort()
        val token = if (direct != null) direct.invoke().orEmpty().trim().ifEmpty { null } else relayToken()
        if (port == null || token == null) return null
        val hooks = RelayTodoHooks(http, port, token)
        return if (kind == CONTEXT) todoContext(input, hooks::context) else blocked(input, hooks, port, token, wake)
    }

    /**
     * The Stop hook's block, with what is queued for the session under a local relay only (a cloud session's queue is
     * its runner's to read).
     */
    private fun blocked(input: String, hooks: TodoHookApi, port: Int, token: String, wake: Boolean): String? =
        stopped(input, hooks, port, token)?.let { blocked ->
            if (wake && direct == null) withMessages(blocked, pendingMessages(http, port, token)) else blocked
        }

    private fun stopped(input: String, hooks: TodoHookApi, port: Int, token: String): String? {
        val api = RelayTodoApi(http, port, token)
        val checks = TodoChecks(GitHub(capture), CommandCheck(capture, environment.operatingSystem))
        val stop = TodoStop(api, hooks, checks, Transcripts(files)::pullRequestsOf, io)
        return runBlocking { stop.decide(input) }
    }

    private fun relayPort() =
        environment["OSTROM_RELAY_URL"]?.let { RELAY_URL.matchEntire(it) }?.let { it.groupValues[1].toInt() }

    private fun relayToken() = environment["OSTROM_RELAY_TOKEN_FILE"]?.let(::token)

    private fun token(file: String): String? = try {
        files.read(file.toPath()) { readUtf8() }.trim().ifEmpty { null }
    } catch (_: IOException) {
        null
    }

    /** The hooks' names after `ostrom hook`. */
    companion object {
        /** The Stop hook. */
        const val STOP = "todo-stop"

        /** The SessionStart (compact, resume) hook. */
        const val CONTEXT = "todo-context"

        /** Both. */
        val KINDS = setOf(STOP, CONTEXT)

        /** `todo-stop --wake`: once the todo lets the stop pass, the hold for a wait's answer runs ([run]'s `then`). */
        const val WAKE = "--wake"

        /** The relay's port, which a direct call to the server does not use. */
        private const val NO_PORT = 0
        private const val MAX_INPUT = 8 shl 20
        private const val READ_MILLIS = 5_000
        private val RELAY_URL = Regex("http://127\\.0\\.0\\.1:(\\d{1,5})/?")
    }
}

/** [console], whose stdin is [event], already read: the next hook of the same process reads it again. */
private class Replayed(private val console: Console, private val event: StandardInput) : Console by console {
    override fun readStandardInput(maxBytes: Int, timeoutMillis: Int) = event
}
