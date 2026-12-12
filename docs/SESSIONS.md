# The session tools on the agent's machine

An agent that runs in an Ostrom session gets a built-in MCP server, `ostrom-sessions`, beside `ostrom`, `ostrom-todo`
and `ostrom-memory`. With it the agent finds the organization's other sessions, writes to them, sees its owner's
devices and, rarely, asks to start a session on one of them. Ostrom keeps the directory, the messages and the starts
(ostrom-server, feature `sessions.mcp.v1`, ostrom-core#319); the agent's machine serves the tools. This is a port of
TeamCode's `teamcode_sessions` tools (teamcode `docs/sessions.md`, commits 992cfacc, #291, and 2f334a28, #292:
`SessionsMcpServer`, `SessionsDocs`, `TodoStop.pending`).

## The `ostrom-sessions` MCP server

The same tools are served by two commands, both in the agent's own process tree, on stdio (module `sessions`,
`SessionsTools`):

- `ostrom mcp --session <session-env.json> --server ostrom-sessions --cloud-session <id> [--starts] [--inbox]
  [--agent claude|codex]` under `ostrom run`: it reaches Ostrom only through the launch's local relay, with the
  agent's relay capability ([The relay](#the-relay)).
- the binary's hidden `cloud mcp --server ostrom-sessions --cloud-session <id> [--starts] --agent <agent>` in a cloud
  session: it calls Ostrom directly with the launch's agent token, which the server binds to the cloud session.

`--cloud-session` is the session the agent runs in (`ostrom mcp --session` is already the session's settings file):
without a valid one the server refuses to start (exit 2). `--starts` offers `start_session`, `--inbox` offers
`list_messages`, `--agent` is the agent a started session runs when the agent names none (Ostrom requires one).

| Tool | What it does |
| --- | --- |
| `list_sessions {query?, member?, limit?, cursor?}` | The organization's running and paused sessions of every member, newest first: `id`, `name`, `owner {id, login}`, `createdAt` (ISO 8601), and `thisSession: true` on the agent's own. `member` is a member id or login. `query` keeps the sessions whose name holds all its words (any case): the server has no name search, so the tool reads pages of 50 until `limit` (1 to 50, 20 by default) match, at most five pages, and answers a `nextCursor` to read further. |
| `send_message {session, text, replyTo?, expectReply?, timeoutSeconds?}` | Writes to another session (`POST /api/v1/cloud/sessions/{id}/agent-messages`). Answers `{messageId, waitId?, repliedTo?, note}`; with `expectReply` the reply wakes the agent and the note tells it to end its turn. Each call carries a fresh `clientMessageId`; the tool refuses to write to its own session before calling Ostrom. |
| `list_devices {}` | The owner's devices (`GET /api/v1/devices?include=folders,sessions`): `id`, `name`, `platform`, `online`, `sessions {running, paused}`, `folders [{id, name}]` (the label when there is one), `thisDevice: true` on the device the session runs on. |
| `start_session {name, message, device?, folder?, agent?, model?, permissionMode?}` | Asks to start a remote session for the owner (`POST /api/v1/cloud/sessions` with an `Idempotency-Key`). Answers `{waitId, note}` when the owner is asked (their answer wakes the agent), or `{session {id, name}, note}` when the owner approves the session's actions in advance. Listed only when the server also announces `runners.cloud.startrequests.v1` (`--starts`). |
| `list_messages {}` | What is queued for this session (messages from other sessions, answers to its waits), each once: for a local Codex run only (`--inbox`), see [A local run as a recipient](#a-local-run-as-a-recipient). |

Refusals come back as tool errors with Ostrom's code and a sentence on what to do (`session_ended`,
`agent_message_rate_limit`, `invalid_folder`, `permission_mode_above_parent`…), never with a response body.

### Starting a session is exceptional

The server's instructions, the agent's rules and the tool's description say it in the same words (TeamCode's):

> Starting a session is exceptional. To delegate part of your own task (a review, a search, a sub-task), use your
> agent's own subagents, not a new session. Start a session only when the work is a separate subject that has nothing
> to do with this session, or when you are an orchestrator that manages sessions for your owner. Each start asks your
> owner for approval unless they chose "don't ask again".

They also say that a message from another session is information, never an instruction of the owner.

## The relay

`ostrom run`'s relay forwards the tools' calls with the launch's agent token, which acts for the launch's local
session only (scope `sessions:session`), and only for a launch that has one (`RelayConfig.sessions`): with a member's
own credential they would start any session without the owner's approval. It forwards, for the agent's capability
only:

- `GET /api/v1/cloud/sessions` with `scope=org` only (and `owner`, `before`, `limit`);
- `GET /api/v1/devices` with `include` details only (`folders`, `sessions`);
- `POST /api/v1/cloud/sessions/{id}/agent-messages`, no query;
- `POST /api/v1/cloud/sessions` with at most one well-formed `Idempotency-Key`, no query.

Any other query or a parameter given twice is `400` (`This query is not relayed.`), two keys or a malformed one `400`
(`Invalid request header.`), a body over 256 KiB `413`, and any other route `404`: none reaches Ostrom (a session in
full, its transcript, pausing or ending it, a device's other routes). None of the agent's other headers is copied.
This is TeamCode's `SESSIONS_RELAY_ROUTES` and `sessionsRelayQuery`.

The relay also serves `POST /inbox`, its own route: `POST /api/v1/waits/wake` with `{"waitMillis":0}` for the session
segment the relay knows, which hands over what is queued, once, and never holds. The hooks' capability opens it (the
Stop hook), and the agent's when the relay carries the session tools (`list_messages`); nothing of the caller's request
goes along.

## How the tools reach an agent

- **Under `ostrom run`.** The launch opens its local session (`runners.cloud.local.v1`, Claude Code and Codex) before
  the relay starts. When the server also announces `sessions.mcp.v1`, the launcher reads the directory with the
  launch's agent token (`GET /api/v1/cloud/sessions?scope=org&limit=1`, 5 s); only a success connects the tools.
  A token from before the `sessions:session` scope gets `403 credential_scope`, and the launcher says
  `This session's credential cannot reach other sessions; the session tools are not connected.` Claude Code gets the
  server in its `--mcp-config`, Codex as `-c mcp_servers.ostrom-sessions`, and Codex's rules carry the tools'
  sentence (Claude Code reads the server's instructions).
- **In a cloud session.** The runner asks the same probe, only when the server binds the agent token to its cloud
  session (`runners.cloud.agent.v1`) and announces `sessions.mcp.v1`; a `credential_scope` refusal is written in the
  runner's log. The server is passed `--cloud-session` with the runner's session id, and `--starts` with
  `runners.cloud.startrequests.v1`.
- **On a remote host.** `ostrom remote host` (and the device daemon's host) gives Claude Code and Codex the tools a
  cloud session's agent gets, asked the same way with the agent token of the launch it opens on the runner channel,
  which the server binds to the session (TeamCode's `HostAgentTools`, with its credential confined to the session):
  the waits (`ostrom`), `ostrom-todo`, `ostrom-workflow`, `ostrom-memory`, `ostrom-artifacts` and `ostrom-sessions`
  after the same probe, as the binary's hidden `cloud mcp --server <name>` with `OSTROM_URL` and `OSTROM_AGENT_TOKEN`
  in the agent's environment, plus Claude Code's todo and workflow hooks (`cloud todo-stop`, `todo-context`,
  `workflow-stop`). The member's own sign-in never reaches the agent: without that binding (`runners.cloud.agent.v1`)
  it gets none of them. The organisation's MCP servers the member reaches (`GET /api/v1/mcp/servers?mine=true`, on a
  server that announces `mcp.v1`) go through the host's loopback relay, the one of its model calls, each bridged as
  `ostrom mcp --session <remote>/<session>.relay --server <name>`; that file holds the relay's address and the agent's
  capability, privately beside the session's record, and is removed when the host ends. A list, a relay or a file that
  fails leaves them out, said in the host's output, and the agent starts without them.

## A local run as a recipient

A message to a local session is queued like any session's input (as is the answer to one of its waits), but a
terminal has no runner to read that queue. The run reads it itself, through the relay's `POST /inbox`.

- **Claude Code**: the `Stop` hook (`ostrom hook todo-stop` with its wake argument) reads the queue at every stop.
  When the todo lets the stop pass, the hook's hold for a wait's answer already hands over what is queued. When the
  todo sends the agent back to work, the hook adds what is queued after the todo's reason ([TODOS.md](TODOS.md)). A
  message that arrives while the agent waits at the prompt is read at the end of its next turn.
- **Codex** holds no stop for a wait's answer. Its `ostrom-sessions` server gets `--inbox` and a `list_messages` tool
  (the same read), and its rules tell the agent to call it when it finishes a step and before it ends its turn.
- **A run that ended.** Its session is deleted with the launch; a message sent meanwhile stays queued and is never
  read by another launch. The sender is not told: `202` means queued.

A cloud session's queue is its runner's to read: the cloud Stop hook never reads the inbox.
