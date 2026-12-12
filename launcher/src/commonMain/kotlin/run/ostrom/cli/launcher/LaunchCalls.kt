// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.launcher

import run.ostrom.cli.launcher.team.TeamHook
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A launch created by Ostrom. */
internal data class Launch(val launchId: String, val agentToken: String)

/**
 * The feature key of the Stop hook's hold (`POST /api/v1/waits/wake`), `ServerFeatures.WAITS_WAKE` of ostrom-core: the
 * launcher depends on no other module, so the CLI's tests check that the two are the same.
 */
const val WAITS_WAKE = "waits.wake.v1"

/**
 * The feature key of the session todo (`ServerFeatures.TODOS` of ostrom-core): the launcher depends on no other
 * module, so the CLI's tests check that the two are the same.
 */
const val TODOS = "todos.v1"

/**
 * The feature key of the agent memory (`ServerFeatures.MEMORY` of ostrom-core): the `ostrom-memory` MCP server. The
 * launcher depends on no other module, so the CLI's tests check that the two are the same.
 */
const val MEMORY = "memory.v1"

/**
 * The feature key of a workflow step's delivery (`ServerFeatures.WORKFLOWS_DELIVER` of ostrom-core): the
 * `ostrom-workflow` MCP server and the Stop hook that sends a step's agent back to work. The launcher depends on no
 * other module, so the CLI's tests check that the two are the same.
 */
const val WORKFLOWS_DELIVER = "workflows.deliver.v1"

/**
 * The feature key of the artifacts (`ServerFeatures.ARTIFACTS` of ostrom-core): the `ostrom-artifacts` MCP server,
 * connected when the publication policy lets the launch's agent publish. The launcher depends on no other module, so
 * the CLI's tests check that the two are the same.
 */
const val ARTIFACTS = "artifacts.v1"

/**
 * The feature key of the session activity (`ServerFeatures.SESSIONS_ACTIVITY` of ostrom-core): the hooks report
 * whether the agent works or waits for a person. The launcher depends on no other module, so the CLI's tests check
 * that the two are the same.
 */
const val SESSIONS_ACTIVITY = "sessions.activity.v1"

/**
 * The feature key of the launch and session labels (`ServerFeatures.SESSIONS_LABELS` of ostrom-core). The CLI's tests
 * check that the two are the same.
 */
const val SESSIONS_LABELS = "sessions.labels.v1"

/**
 * The feature key of the capacity controller (`ServerFeatures.CAPACITY_PACING` of ostrom-core): the hooks give the
 * agent the session's capacity advice. The CLI's tests check that the two are the same.
 */
const val CAPACITY_PACING = "capacity.pacing.v1"

/**
 * The feature key of the session tools (`ServerFeatures.SESSIONS_MCP` of ostrom-core, ostrom-core#319): the
 * `ostrom-sessions` MCP server of a launch that has a local session. The launcher depends on no other module.
 */
const val SESSIONS_MCP = "sessions.mcp.v1"

/**
 * The feature key of sessions started by a session (`ServerFeatures.RUNNERS_CLOUD_START_REQUESTS` of ostrom-core):
 * `ostrom-sessions` then offers `start_session`.
 */
const val RUNNERS_CLOUD_START_REQUESTS = "runners.cloud.startrequests.v1"

/**
 * The hooks a session runs besides Ostrom's own.
 *
 * @property waitsWake The server holds the Stop hook for a wait's answer ([WAITS_WAKE]), for Claude Code only.
 * @property todos The server serves the session todo ([TODOS]): its MCP server and hooks are installed.
 * @property workflowDelivery The server takes a workflow step's delivery ([WORKFLOWS_DELIVER]): the `ostrom-workflow`
 * MCP server is connected.
 * @property team The team hooks the member approved, installed, that the session runs.
 * @property memory The server serves the agent memory ([MEMORY]): the `ostrom-memory` MCP server is connected.
 * @property artifacts The server serves the artifacts ([ARTIFACTS]) and its policy lets the agent publish now: the
 * `ostrom-artifacts` MCP server is connected and the agent's own artifact tools are turned off.
 * @property activity The hooks report whether the agent works or waits for a person ([SESSIONS_ACTIVITY], not
 * `--no-activity`), for Claude Code and Codex.
 * @property guidance The hooks give the agent the session's capacity advice ([CAPACITY_PACING], not `--no-guidance`),
 * for Claude Code and Codex.
 * @property local The launch opens its local session ([LocalSession], [RUNNERS_CLOUD_LOCAL]), for Claude Code and
 * Codex.
 * @property sessions The server serves the session tools ([SESSIONS_MCP]): a launch whose local session opened, and
 * whose agent token reads the organization's directory, connects `ostrom-sessions`.
 * @property sessionStarts The server starts sessions from a session ([RUNNERS_CLOUD_START_REQUESTS]).
 */
@Suppress("LongParameterList") // one flag per hook family the server serves
internal class LaunchHooks(
    val waitsWake: Boolean,
    val todos: Boolean,
    val workflowDelivery: Boolean,
    val team: List<TeamHook> = emptyList(),
    val memory: Boolean,
    val artifacts: Boolean = false,
    val activity: Boolean = false,
    val guidance: Boolean = false,
    val local: Boolean = false,
    val sessions: Boolean = false,
    val sessionStarts: Boolean = false,
)

/**
 * What a launch read of Ostrom before its agent starts ([AgentLaunchUseCase]).
 *
 * @property variables The member's environment variables the agent starts with ([MemberVariables]), or null.
 */
internal class LaunchReads(
    val pack: SessionPackage?,
    val keys: String,
    val mcp: List<String>,
    val inference: Boolean,
    val hooks: LaunchHooks,
    val variables: Map<String, String>? = null,
)

/**
 * [read]'s outcome, to be given later: its value, or the [LaunchStopped] it threw, thrown again when asked, so that a
 * launch says its stops in its own order. Any other failure, a cancellation included, goes through at once.
 */
internal suspend fun <T> stopOf(read: suspend () -> T): () -> T {
    val value = try {
        read()
    } catch (e: LaunchStopped) {
        return { throw e }
    }
    return { value }
}

/** The calls of a launch to Ostrom before the agent runs, with the device token or the launch's agent token. */
internal class LaunchCalls(private val dependencies: LaunchDependencies) {
    private val trust = PackageTrust(dependencies.server, dependencies.files, dependencies.clock::now, dependencies.say)
    private val team = LaunchTeam(dependencies)

    /**
     * `--dry-run`: every read a launch makes before the agent starts, and the harness that would apply (the package,
     * verified, says itself; then the MCP servers), with nothing written, no launch created and nothing started. A read
     * that would stop the launch stops the dry run with the same code. Not checked: the agent's own setup, which a
     * launch writes in a folder of its own.
     */
    suspend fun dryRun(agent: Agent, repo: String, model: String?, site: LaunchSite): Int {
        val pack = packageOf(repo, site, keep = false)
        instanceKeys()
        val mcp = (mcpServers(site) + pack?.mcpServers.orEmpty()).distinct()
        dependencies.say("ostrom: MCP servers: " + if (mcp.isEmpty()) "none" else mcp.joinToString())
        val modelPart = if (model == null) "" else ", model $model"
        val name = agent.displayName
        // what was not tried is said too: a dry run never reads as a launch that cannot fail
        dependencies.say(
            "ostrom: dry run for $repo$modelPart: the policy, the package and the instance's keys check out; no " +
                "launch was asked of Ostrom and $name was not started",
        )
        return 0
    }

    /**
     * The organisation's policy: stops a refused launch, says its note. A policy that cannot be read stops the launch
     * too: an error of Ostrom never lets an agent the organisation may refuse start (security audit S2-34).
     */
    suspend fun checkPolicy(agent: Agent, model: String?, site: LaunchSite) {
        val query = "agent=${Routes.encode(ostromName(agent))}&dev=${Routes.encode(site.credentials.login)}" +
            model?.let { "&model=${Routes.encode(it)}" }.orEmpty()
        val answer = dependencies.server.get("${Routes.POLICY}?$query", site.credentials.token, POLICY_MILLIS)
        if (answer is ServerAnswer.Failed) {
            val (code, message) = when {
                answer.status == UNAUTHORIZED ->
                    SIGN_IN_REQUIRED to "not signed in to ${site.serverUrl}: run `ostrom login`"
                answer.status == FORBIDDEN -> REFUSED to "refused by your organisation's policy: ${answer.message}"
                // a member of several organisations who named none: the server cannot choose for them
                answer.type == ORG_REQUIRED -> USAGE to
                    "you are a member of several organisations: add --org <name>, set OSTROM_ORG, or run `ostrom init`"
                else -> UNREACHABLE to
                    "your organisation's policy could not be checked (${answer.message}): the agent is not started"
            }
            stop(code, message)
        }
        val body = (answer as ServerAnswer.Ok).body
        // only an explicit yes lets the agent start: a page that is not the policy (a proxy, a portal) refuses
        when (body.flag("allowed")) {
            true -> body.text("note")?.let { dependencies.say("ostrom: $it") }
            false -> stop(REFUSED, "refused by your organisation's policy: ${body.text("reason") ?: "not allowed"}")
            null -> stop(UNREACHABLE, "your organisation's policy could not be read: the agent is not started")
        }
    }

    /** The launch and its agent token, or the launch stops. */
    suspend fun createLaunch(
        repo: String,
        agent: Agent,
        model: String?,
        site: LaunchSite,
        labels: Map<String, String>,
    ): Launch {
        // labels a server cannot keep are never dropped without a word: the launch stops
        if (labels.isNotEmpty() && SESSIONS_LABELS !in features(site)) {
            stop(USAGE, "this Ostrom server does not keep labels (--label): update it, or start without --label")
        }
        val body = objectOf(
            "repo" to repo,
            "agent" to ostromName(agent),
            "model" to model,
            "labels" to labels.takeIf { it.isNotEmpty() },
        )
        val answer = dependencies.server.post(Routes.LAUNCHES, body, site.credentials.token, LAUNCH_MILLIS)
        if (answer is ServerAnswer.Failed) {
            val (code, message) = when (answer.status) {
                null -> UNREACHABLE to "Ostrom is unreachable at ${site.serverUrl} (${answer.message})"
                UNAUTHORIZED -> SIGN_IN_REQUIRED to "not signed in to ${site.serverUrl}: run `ostrom login`"
                FORBIDDEN -> REFUSED to "launch refused: ${answer.message}"
                else -> UNREACHABLE to "launch not created: ${answer.message}"
            }
            stop(code, message)
        }
        val launch = (answer as ServerAnswer.Ok).body
        val id = launch.text("launchId")
        val token = launch.text("agentToken")
        if (id.isNullOrEmpty() || token.isNullOrEmpty()) stop(UNREACHABLE, "Ostrom gave no launch for this session")
        return Launch(id, token)
    }

    /**
     * Ends the launch when `ostrom run <agent>` ends (AUDIT-SECU-RUNNER-2 R2b): its agent token is revoked at once
     * instead of living out its 24 hours. Never stops anything: a token not revoked expires on its own, and is said. An
     * older
     * server (404, 405) or a token already refused (401) has nothing to say.
     */
    suspend fun endLaunch(launch: Launch) {
        val path = Routes.launch(launch.launchId)
        val answer = dependencies.server.call("DELETE", path, null, launch.agentToken, END_MILLIS)
        if (answer is ServerAnswer.Failed && answer.status !in SILENT_END) {
            val reason = answer.message
            dependencies.say("ostrom: the launch's agent token was not revoked ($reason): it expires on its own")
        }
    }

    /** The verified session package of [repo], null without one; a refused one stops the launch. */
    suspend fun packageOf(repo: String, site: LaunchSite, keep: Boolean): SessionPackage? =
        when (val outcome = trust.fetch(site.serverUrl, site.credentials.token, repo, site.configDirectory, keep)) {
            is PackageOutcome.Verified -> outcome.pack.also { dependencies.say("ostrom: ${it.summary()}") }
            PackageOutcome.None -> null.also {
                dependencies.say("ostrom: no session package for $repo; your organisation's gates apply")
            }
            is PackageOutcome.Refused ->
                stop(SIGNATURE_REFUSED, "session package refused: ${outcome.reason}. The agent is not started.")
        }

    /**
     * The instance's signing keys, the body of `GET /api/v1/instance/keys`, which the hooks check the gate policy
     * with (S2-20): read before the agent starts, never pinned on first use. Unreadable, the launch stops: no gate
     * policy of the session could be trusted, and every action would be held.
     */
    suspend fun instanceKeys(): String =
        when (val answer = dependencies.server.get(Routes.INSTANCE_KEYS, null, KEYS_MILLIS)) {
            is ServerAnswer.Ok -> answer.body.toString()
            is ServerAnswer.Failed ->
                stop(UNREACHABLE, "the instance's keys could not be read (${answer.message}): the agent is not started")
        }

    /** The organisation's MCP servers the relay serves to this agent (`?mine=true`), by name; [say] tells a failure. */
    suspend fun mcpServers(site: LaunchSite, say: (String) -> Unit = dependencies.say): List<String> =
        when (val answer = dependencies.server.get(Routes.MCP_MINE, site.credentials.token, MCP_MILLIS)) {
            is ServerAnswer.Ok -> answer.body.list("items").filterIsInstance<JsonObject>()
                .filter { it.flag("enabled") != false }
                .mapNotNull { it.text("name") }
                .filter { MCP_NAME.matches(it) }
            is ServerAnswer.Failed -> emptyList<String>().also {
                say("ostrom: your organisation's MCP servers are not listed (${answer.message})")
            }
        }

    /**
     * What a launch reads of Ostrom once it has its agent token: the session package, the instance's keys, the MCP
     * servers, whether the models are relayed, what the server serves and the member's environment variables, with
     * the team skills synced meanwhile. None depends on another, so they are asked together (PERF-CLI): the agent
     * waits on one round trip for them, not one each. A refused package stops the launch first, then keys that cannot
     * be read, as when they were asked one after the other; the notes are said in that order too, the team skills'
     * last.
     */
    suspend fun reads(request: LaunchRequest, site: LaunchSite, repo: String, launch: Launch): LaunchReads =
        coroutineScope {
            val keys = async { stopOf { instanceKeys() } }
            // the notes come back with the list they are about: said once it has answered, whichever answer is last
            val mcp = async { mutableListOf<String>().let { notes -> mcpServers(site) { notes += it } to notes } }
            val inference = async { inferenceRelayed(request, site, launch) }
            val features = async { features(site) }
            val artifacts = async { ArtifactsPolicy(dependencies.server).ask(features.await(), site, launch) }
            val skills = async {
                mutableListOf<String>().also { team.syncSkills(request.agent, site, features.await(), it::add) }
            }
            val hooks = async {
                val notes = mutableListOf<String>()
                team.teamHooks(request, site, features.await(), notes::add) to notes
            }
            // read before the agent starts: it begins with the current values in its environment
            val variables = async {
                if (request.variables) dependencies.variables.read(site, features.await()) else VariablesRead(null)
            }
            val pack = packageOf(repo, site, keep = true)
            val read = keys.await()()
            val (servers, notes) = mcp.await()
            notes.forEach(dependencies.say)
            skills.await().forEach(dependencies.say)
            val (teamHooks, hookNotes) = hooks.await()
            hookNotes.forEach(dependencies.say)
            val served = features.await()
            // the Stop hook that holds the agent for a wait's answer: Claude Code only
            val wake = request.agent == Agent.CLAUDE && WAITS_WAKE in served
            val (publishes, publishNote) = artifacts.await()
            publishNote?.let(dependencies.say)
            val given = variables.await()
            given.notes.forEach(dependencies.say)
            val launchHooks = LaunchHooks(
                waitsWake = wake,
                todos = TODOS in served,
                workflowDelivery = WORKFLOWS_DELIVER in served,
                team = teamHooks,
                memory = MEMORY in served,
                artifacts = publishes,
                // Claude Code's and Codex's adapters install the hooks; the other agents have none to report with
                activity = request.activity && SESSIONS_ACTIVITY in served,
                // the same two agents read the advice as their hooks' additional context (TeamCode's)
                guidance = request.guidance && CAPACITY_PACING in served,
                local = LocalSession.wanted(request.agent, served),
                sessions = SESSIONS_MCP in served,
                sessionStarts = RUNNERS_CLOUD_START_REQUESTS in served,
            )
            LaunchReads(pack, read, servers, inference.await(), launchHooks, given.variables)
        }

    /**
     * The features the server announces (`GET /api/v1/capabilities`). A server that cannot say (a failure, an older
     * one) announces none: what depends on a feature is then left out of the session.
     */
    private suspend fun features(site: LaunchSite): Set<String> {
        val client = dependencies.server.client(site.credentials.token, timeoutMillis = CAPABILITIES_MILLIS)
        val answer = typedAnswer { client.capabilities() }
        return answer.valueOrNull()?.features.orEmpty().toSet()
    }

    private suspend fun inferenceRelayed(request: LaunchRequest, site: LaunchSite, launch: Launch): Boolean {
        val choice = site.variable(INFERENCE_VARIABLE)
        return when {
            request.agent != Agent.CLAUDE -> false
            choice in OFF -> false
            choice in ON -> true
            else -> {
                val answer = dependencies.server.get(Routes.INFERENCE_MODELS, launch.agentToken, INFERENCE_MILLIS)
                answer is ServerAnswer.Ok && answer.body.list("data").isNotEmpty()
            }
        }
    }

    /** The routes, limits and names of a launch. */
    companion object {
        private const val UNREACHABLE = 69
        private const val SIGN_IN_REQUIRED = 65
        private const val REFUSED = 77
        private const val SIGNATURE_REFUSED = 78
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val NOT_FOUND = 404
        private const val NOT_ALLOWED = 405
        private const val USAGE = 64
        private const val ORG_REQUIRED = "org_required"
        private const val POLICY_MILLIS = 5_000L
        private const val LAUNCH_MILLIS = 10_000L
        private const val MCP_MILLIS = 5_000L
        private const val KEYS_MILLIS = 5_000L
        private const val END_MILLIS = 5_000L
        private const val INFERENCE_MILLIS = 3_000L
        private const val CAPABILITIES_MILLIS = 3_000L
        private const val INFERENCE_VARIABLE = "OSTROM_INFERENCE"
        private val ON = setOf("on", "1", "true")
        private val OFF = setOf("off", "0", "false")
        private val SILENT_END = setOf<Int?>(UNAUTHORIZED, NOT_FOUND, NOT_ALLOWED)
        private val MCP_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    }
}
