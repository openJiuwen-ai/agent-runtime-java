# 167 Skills and MCP in conversations: design

See [spec.md](spec.md) for scope and requirements. The connector store, the skill markets and generated skills are described in
[167-connector-store-skill-markets](../167-connector-store-skill-markets/design.md).

## 1. Modules

Dependency rules D3 to D6 of issue #167 stay in force: only `adapters-agentcore` names agent-core types, changes to existing
modules are additive, module and package names do not contain "swarm".

```text
agent-service-e2a        routes 20 methods, HTTP paths, error details, executor for slow calls
agent-service-server     server.skill   skill store and RPC handler
                         server.mcp     MCP definitions, credentials and RPC handler
                         server.agent   chat.send fields, session_equipment, assembly of the turn
adapters-agentcore       harness.skill  package format: validate, unpack, pack (no agent-core types)
                         harness.mcp    process-wide MCP connections (hides agent-core types)
                         harness.file   signed download tokens
                         harness.tools  package_skill
```

## 2. Decisions

| No. | Decision | Reason |
|---|---|---|
| SM-1 | Managed skills live in `<data>/profile/agent/workspace/skills`, enterprise `<data>/profile/profile_<tenant>/agent/workspace/skills`; ledger `skills_state.json` | the Python kernel uses the same place (rule D9: personal edition shares data), and the old `<data>/skills` was shared by all tenants |
| SM-2 | The agent scans, first match wins: Java builtin directory, managed directory, then `<data>/skills` | the last one keeps skills that users copied there by hand; it is read-only for the RPCs |
| SM-3 | The Java builtin skill is extracted to `<data>/agent/skills-java/` at start, not into the shared directory | the Python kernel ships a different `workswarm-builtin` whose instructions need Python scripts; the two must not overwrite each other |
| SM-4 | The builtin skill keeps the name `workswarm-builtin` | the WebUI hard-codes that name in "Create via chat" |
| SM-5 | A new tool `package_skill` replaces the Python packaging scripts | `bash` needs bubblewrap (Linux only) and an approval per command; the tool needs neither |
| SM-6 | The agent never writes into a skills directory; the Save click installs | a skill is a permanent instruction to the model, so the user decides |
| SM-7 | Disabled names go into the `SkillUseRail` constructor of each turn | agent-core has the filter; the personal edition builds an agent per turn; a pooled agent of the enterprise edition is rebuilt when the names change (EX-3) |
| SM-8 | `SystemPromptRefreshRail` renders the system prompt again as the last step before every model call, for every agent of the harness | agent-core builds the prompt before the rails add their sections. The first model call of each turn lacked the skill list, date, project directory and response rules |
| MC-1 | Connections are owned by one process-wide `McpConnections`, never passed through `HarnessOptions.mcps()` | every agent has the card id `harness-deep-agent`, and agent-core shares servers by that id: one session's server and credentials would appear in all others and stay after the turn |
| MC-2 | Every connection gets its own id, the name plus a random part; scope and full definition are compared directly to reuse one | agent-core ignores changes to args, env, headers and timeouts under an unchanged id. Two connections with the same definition must coexist when a server is reconnected during a turn, and an id derived from the definition would put a hash of its secrets into the logs |
| MC-3 | A connection is registered under a private tag and attached to one agent through its ability manager | only the turn that selected the server sees it |
| MC-4 | Connections stay open between turns and are closed when the server is disconnected, edited or deleted and no turn uses it, or when no turn used it for 30 minutes | a stdio server would otherwise start a process per message; without the idle limit, connections of users who never disconnect would pile up |
| MC-5 | `state.json` is shared with Python; credentials go to a Java-owned encrypted file | Python derives its key from machine and user identifiers that Java cannot reproduce reliably |
| MC-6 | MCP tools run without approval | same as Python; the permission rail only asks for tools its policy names |
| MC-7 | (replaced by OA-1 for packaged connectors; stays true for servers the user registers) No OAuth; a server that demands it fails with `MCP_AUTH_REJECTED` | agent-core-java has no OAuth support |
| MC-8 | Tenants get no `stdio` servers and no process environment in `${VAR}` | either would hand the secrets of the server process to a tenant |
| MC-9 | The credential store encrypts with AES-256-GCM from the JDK | the `CredentialDecryptor` chain of the adapters can only decrypt |
| MC-10 | A `${VAR}` in the host or path of an address is refused, in the query it is allowed | agent-core logs scheme, host and path of every address |
| MC-11 | 100 s to start a `stdio` server, 30 s to connect to a remote one and for every call; `timeout_s` replaces both, up to 600 s | the first `npx` start downloads the package, and the WebUI form has no timeout field; 110 s is the limit of an HTTP answer |
| EX-1 | (extended by EX-9: pools for connects, waits and agent runs; `mcp.list` and `mcp.show` left the dispatch pool) `mcp.connect` and the import methods run on their own bounded executor | the WebSocket dispatch pool has four threads; four slow connects would block chat and even cancel. `mcp.show` can also open a connection, after a restart; it stays on the dispatch pool, one at a time, and others get an empty tool list |
| EX-2 | Tokens for `chat.file` use the format and secret lookup of Python's `file_download_token.py` | the file server that validates them is part of the Python WebUI |
| EX-3 | `PooledTurnFactory`: a turn without MCP servers of its user borrows an agent from the `AgentPool` of the enterprise edition, and the disabled skills are part of what the agent was built for. A turn with such servers gets an agent of its own | a pooled agent would keep its MCP lease while it is idle, so the connection would neither be closed after its idle time nor checked before the next turn. Added skills need no rebuild, because `SkillUseRail` reads the directories before every model call |
| EX-4 | The options of an enterprise instance (MCP and permission templates, react settings, prebuilt skills, write quota) are added to those of the turn through `EquippedAgentFactory.InstanceOptions`. The MCP servers of the templates and those the user selected are both available | the templates replace `mcp.servers` of `config.yaml`; the servers a user registers are a separate list |
| EX-5 | `PrebuiltSkillInstaller` and `SkillStore` take the same lock per skills directory (`SkillDirectoryLocks`), but not during a download. Known limit: another process on the same directory, for example the Python kernel, is not locked out, so one of two simultaneous changes to `skills_state.json` can be lost | a file lock would have to be honoured by both kernels |
| EX-6 | The MCP servers of the templates go through `McpConnections.acquireAvailable`, in a scope of tenant and instance, no longer through `HarnessOptions.addMcpServers` | the reason of MC-1: until 2026-12-28 every agent of a pod, also of other users, was offered the template servers of all others and could call them with their credentials. `timeout_s` of a template now applies, too |
| EX-7 | A template server that cannot be connected is left out of the agent; only a turn that selects it by name fails, with `enterprise_preset_mcp_unavailable` | as in Python: a broken entry of an administrator must not stop every conversation |
| EX-8 | A pooled agent keeps its template servers for its lifetime. Before it serves another turn, `ReusableAgent` asks whether they still answer; if not, or when a missing one is due for another attempt (1 to 30 s, ten times what the failed one took), the agent is built again | a session keeps the servers it started with when a template changes, and works again after a server was restarted |
| CT-1 | Failed `skills.*` calls answer with the texts of the Python kernel, also as `message` in the details; exceptions keep their English text | the shared test cases compare the texts, the WebUI shows them when it has no translation, and the model reads the English ones from `package_skill` |
| CT-2 | A turn ends with `chat.final` and then `chat.processing_status`, which is the terminal frame | the enterprise gateway ends its event stream at the status, so an answer after it was lost for every HTTP client |
| CT-3 | Checks for symbolic links start at the trusted root (session store, project), not at the root of the file system | the gateway replaces `<data>/agent` and `<data>/workspace` by links when it first starts; afterwards sessions could not be created and no file could be delivered |
| CT-4 | (since phase three an installation from the hub adds a version and a rebuild renews one) `skills.versions.list` and `skills.get` with a version read the archive the Python kernel wrote; nothing here writes it | both kernels share the skills directory |

## 3. Interfaces between the parts

The signatures are in the code; this table says who calls whom.

| Type | Used by | Contract |
|---|---|---|
| `HandlerResult.fail(code, message, details)` | both handlers | `details` is merged into `body.details`; the gateway hands that object to the WebUI |
| `E2ARequestHandler.skills(context)`, `mcp(context)` | dispatcher | one entry point per family; the handler switches on `context.method()` |
| `SkillPackages` | `server.skill`, `package_skill` | one validator for both, so a packaged skill can always be saved |
| `FileDownloadTokens` | event mapper, `skills.import_local` | issues and resolves tokens |
| `McpConnections` | `server.mcp`, turn assembly | `connect`, `disconnect`, `acquire` a lease for one turn, `acquireAvailable` a lease for the servers of a template |
| `HarnessOptions.disabledSkills`, `mcpLease` | turn assembly | consumed by `HarnessAgentFactory` |
| `ExtensionPaths` | server | skills directory, MCP directory and scope of one request |
| `TurnEquipment` | chat handler to assembly | skill directories, disabled skills and MCP servers of one turn |
| `McpServerCatalog.resolve(names)` | chat handler | selected names to connectable definitions; unknown and disconnected names are dropped |

## 4. One chat turn

1. `AgentServerHandler.chat` reads `mcp`, `skills` and `metadata`, resolves the MCP names and binds a `TurnEquipment` next to the
   model. It stores `session_equipment` after step 3.
2. The model sees a `<request_context>` block with the chosen skills and the scene before the user text. The stored history keeps
   the plain text.
3. The assembly acquires the MCP leases (servers of the user, then of the templates), then the command runtime, then builds the agent. When a step fails, the earlier ones are
   released.
4. `stop()` of the turn's handler closes the agent, the command runtime and the lease.
