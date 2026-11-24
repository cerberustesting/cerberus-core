# MCP Delta (`/mcpdelta/mcp`)

MCP Delta is a second MCP endpoint served by the Cerberus web app, next to `/mcp`. It has 5 tools
instead of one tool per operation:

| Tool | What it does |
|---|---|
| `read` | Renders any Cerberus object as a text document (testcase, folder, application, service, datalib, campaign, robot, environment…), an execution analysis, or the outline of a page |
| `find` | Finds where a value is used: matching document lines across a folder, an application, a label or everything |
| `write` | Applies whole documents, `old text → new text` edits or replace rules, validated first and written in one transaction; `dryRun` simulates exactly |
| `run` | Queues executions or campaigns, waits for them and returns the failures already analysed; also drives debug sessions |
| `undo` | Restores what a write changed, if nobody modified it since |

It reads and writes the same tables as the web app, and executions go through the same queue
(`QueuedExecutionService`) and debug service (`DebugExecutionService`). The sources live in
`org.cerberus.core.mcpdelta`; `mcpdelta.host` is the only part that knows about the web app.

## Enabling it on an instance

1. Deploy the WAR. The database migration creates the parameter `cerberus_mcpdelta_enable` with
   the value `false`: the endpoint answers `403 MCP Delta is disabled` until it is turned on.
2. In *Administration > Parameters*, set `cerberus_mcpdelta_enable` to `true`. Parameters take up to
   60 seconds to leave the cache. `/mcp` keeps its own toggle, `cerberus_mcp_enable`; each endpoint
   can be on or off independently.
3. Optional: set `cerberus_log_mcpcalls` to `true` to log every call in *Log Viewer*, with the
   caller and the tool (`delta/read`, `delta/write`…), never the arguments.

## Connecting a client

The address is the one used in the browser, context path included, followed by `/mcpdelta/mcp`
(for example `https://cerberus.example.com/Cerberus/mcpdelta/mcp`). Authentication is exactly the
one of `/mcp` (see [AUTHENTICATION.md](AUTHENTICATION.md)): both paths share the same Spring
Security filter chain and `McpApiKeyAuthFilter`.

**Keycloak instance (OAuth).** No header to configure: an unauthenticated call gets
`401 WWW-Authenticate: Bearer resource_metadata=".../.well-known/oauth-protected-resource/mcpdelta/mcp"`
(RFC 9728), and the client runs the login flow against Keycloak itself.

```bash
claude mcp add --transport http cerberus-delta https://cerberus.example.com/Cerberus/mcpdelta/mcp
```

Then `/mcp` in Claude Code opens the Keycloak login. A client that cannot send headers, such as a
claude.ai custom connector, needs this mode.

**Local authentication.** HTTP Basic with the Cerberus login and password, or the personal API key
of the user (*My profile*) in `X-API-KEY`:

```bash
claude mcp add --transport http cerberus-delta https://cerberus.example.com/Cerberus/mcpdelta/mcp --header "X-API-KEY: <personal API key>"
```

## Who can do what

Unlike `/mcp`, Delta acts as the authenticated user and checks the Cerberus roles of that user
(Keycloak roles and the `userrole` table, merged). Testcases, objects and queue entries it creates
or modifies carry the user's login (`UsrCreated`, `UsrModif`). A refused call says which role is
missing and changes nothing.

| Operation | Role |
|---|---|
| `read`, `find`, waiting for a tag | `TestRO` |
| Create or modify testcases | `Test` |
| Delete testcases, create, modify or delete folders | `TestAdmin` |
| Labels | `Label` |
| Data library | `TestDataManager` |
| Applications, services, robots, environments | `Integrator` |
| Campaigns, executions, debug sessions | `RunTest` |
| Invariants, campaign event hooks | `Administrator` |
| Writing another user's context | `Administrator` |

`write` with a plan (`plan`) and `undo` check the same roles as the write they apply or revert.

## Security

- **Origin.** A request without an `Origin` header (CLI clients, server-to-server) is served. A
  browser request is served only from the instance's own origin or an origin listed in
  `org.cerberus.mcpdelta.allowedOrigins`; anything else gets `403 Origin not allowed`.
- **Size.** A request body above 10 MB is refused (`413`).
- **Secrets in answers.** Values that are secrets never reach the model: Delta shows `***` for
  service and robot passwords, data library entries that are encrypted or named like a secret
  (`password`, `token`, `api key`, `client secret`…), service headers and body parameters carrying a
  credential (`Authorization`, `Bearer …`, a JWT), and the properties of an execution named like a
  secret (also where the engine repeats their value in a message). Writing `***` back keeps the stored
  value, so a document read and written back never loses a secret.
- **Journal.** `undo` relies on a journal holding the rows exactly as they were before each write,
  secrets included (datalib passwords, service headers). It is kept in
  `<catalina.base>/mcpdelta` by default, a folder the web app never serves, and should stay so.

## Long runs and answers

- A call always answers within about 50 seconds, the time MCP clients wait. A `run` waits up to
  45 seconds, then says where each running execution is (step, time so far, usual duration);
  `run {tag}` goes on waiting. If a call needs more time (a slow database or robot), it answers with
  what it has already done (`write applied as d12`, `queued under tag X`) and the work goes on.
- Cerberus' queue stops waiting for the engine after `cerberus_queueexecution_timeout` (10 minutes
  by default) and marks the entry `ERROR` / `Read timed out`, while the execution goes on. Delta
  follows the execution itself and reports its real status, with a note saying why the queue shows
  `ERROR`. It never queues such an execution again.
- A run can carry its own tag (`run {refs, tag:"TNR-VP-20261124-S02"}`, also in `write {run:{tag}}`).

## Reading executions

- `read run:<id>` folds the execution: values are cut at 40 characters, and the answer says so.
  `read run:<id> props=a,b` gives those properties whole; `full:true` gives every line, message and
  value whole.
- Every file of an execution is listed with its id. `read file:<id>` returns a log or a text file, a
  page source as an outline, a screenshot as an image the model sees (scaled down above 1568 px).
  `read file:<id> raw from=N` returns the file as stored, from character N.

## JVM properties (all optional)

| Property | Default | Purpose |
|---|---|---|
| `org.cerberus.mcpdelta.home` | `<catalina.base>/mcpdelta` | Folder of the undo journal |
| `org.cerberus.mcpdelta.grid` | the active robot executors without credentials, chrome first, tried in turn | Selenium grid used to outline a live page (`read` of `live:<url>`) |
| `org.cerberus.mcpdelta.allowedOrigins` | none | Comma-separated browser origins allowed besides the instance's own |

## Limits

- The *systems* a user is restricted to (`usersystem`) are not enforced, as on `/mcp`.
- The `executor` option of `run` is refused: Cerberus picks the robot executor itself.
- Outlining a live page needs a Selenium grid reachable from the server without credentials (a
  robot executor, or `org.cerberus.mcpdelta.grid`). A grid that does not answer is skipped and tried
  last for the next 10 minutes. Outlines of pages saved by executions always work.
- A data library entry is identified by its name, system, environment and country, but Cerberus does
  not enforce that these are unique. When several entries share them, Delta says so, shows the first
  one and refuses to change or delete it: give each entry its own key first.

## Troubleshooting

| Answer | Cause |
|---|---|
| `403` `MCP Delta is disabled` | `cerberus_mcpdelta_enable` is not `true`, or was changed less than 60 seconds ago |
| `401` `Unauthorized` | No credentials, wrong password or API key, expired token, or (Keycloak) a token without the audience `org.cerberus.keycloak.mcp.audience` when it is configured |
| `403` `Origin not allowed` | Browser call from another origin: add it to `org.cerberus.mcpdelta.allowedOrigins` |
| `… lacks the role X …` | The user needs that role in *User Manager* |
