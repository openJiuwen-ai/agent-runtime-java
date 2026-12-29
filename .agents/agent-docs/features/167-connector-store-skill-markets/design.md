# 167 Connector store, skill markets and generated skills: design

See [spec.md](spec.md) for scope and rules. The decisions SM, MC, EX and CT of [167-skills-mcp](../167-skills-mcp/design.md) stay in force.

## 1. Decisions

| No. | Decision | Reason |
|---|---|---|
| HB-1 | `HubAccess` and `ArtifactDownloads` in `harness.hub` are the only way to a hub or a package. Every hop of a redirect is checked against the allowed hosts, credentials stay with the first host, size and time are limited while reading | packages and the addresses in catalogs are untrusted. Python follows no redirect |
| HB-2 | The configured hub token goes to the configured hub only. A tenant cannot name another market (`market_url`) | Python sends the token to any address a request names, and lets a tenant choose the target of a request of the server |
| HB-3 | Catalogs are cached in memory, 3 minutes for connectors, 10 for skills; a stale list is shown while a new one loads | Python writes an SQLite file and thumbnails; the signed icon addresses expire within minutes |
| SK-1 | `SkillStore.install` is the one transaction for uploads, markets, sources, documents and rebuilds | undo, name conflicts and the ledger must not differ by origin |
| SK-2 | Skill packs are refused as in Python with the function switched off | default of the product |
| SK-3 | An `auth_ref` of a source is not used | Python parses it and its only provider never sends it. Sending it would let a template send any variable of the server to any address |
| SK-4 | A wrong source entry disables itself, not all sources | Python drops the whole configuration |
| SK-5 | The ClawHub token stays in `skills_state.json` as plain text, readable for the owner only | the file is shared with the Python kernel |
| GN-1 | A silent run is a chat turn on a session in a private temporary directory: the same agent, tools and permission rails, no list entry, deleted afterwards. Whatever needs an approval ends the run | nobody could answer the approval |
| GN-2 | The directories of a task are copied into the workspace of the run and copied back only after a run without an error | the file tools refuse absolute paths, and a failed run must leave the original untouched |
| GN-3 | The agent of a silent run never enters the pool of the enterprise edition | its workspace is gone afterwards |
| GN-4 | A document is read as UTF-8, GB18030 or Word text and handed to the agent as UTF-8. PDF is refused | the file tools read UTF-8 only; a PDF needs a new library |
| GN-5 | Only an uploaded file is accepted as the document | Python reads any path of the server, whose content would end up in a skill the user can read |
| GN-6 | A rebuild works on a copy and replaces the skill at the end if it is unchanged. The experience is cleared only then | Python clears it first, so a failed run loses it |
| ST-1 | The package directories, `hub_state.json` and `state.json` have the format of the Python kernel | both kernels share them |
| ST-2 | `McpPackageConnections` puts a package through the same `McpConnections` and `McpConnectAttempts` as a server the user registered | one set of rules for cancel, joining and rollback |
| ST-3 | `cli` and `stdio` packages are refused for a tenant | rule MC-8 |
| ST-4 | A program of a `cli` package gets a fixed list of variables and the credentials its package declares, not the environment of the server | Python passes everything, including model keys |
| ST-5 | A login of several steps answers `auth_required` again for the next step | Python goes on polling, so the user never sees the second address |
| OA-1 | OAuth is implemented in the server module: discovery (RFC 9728, RFC 8414), registration (RFC 7591), PKCE (RFC 7636), resource (RFC 8707), revocation (RFC 7009), issuer check (RFC 9207); IETF standards, cited from knowledge | agent-core-java has no OAuth support. The token reaches the connection as a header |
| OA-2 | Tokens and pending logins are stored in the encrypted credential store, under names no request can address | Python keeps pending logins as plain JSON |
| OA-3 | The callback is accepted from the gateway only: channel `gateway`, and when `JIUWENSWARM_GATEWAY_INTERNAL_TOKEN` is set, a WebSocket handshake with that secret. There is no HTTP path | the channel alone is written by the client |
| OA-4 | For a tenant, every address of a login must be public and HTTPS | the package names the addresses, and the server calls them |
| EX-9 | Four bounded pools (`CallPools`): connects, waits for a person (`mcp.wait_auth`), agent runs (`skills.create_from_knowledge`), other slow calls | each kind can hang for minutes and would block the others |
| OA-5 | A token is renewed when less than ten minutes or half of its lifetime remains, and once after a 401. A failed renewal is remembered for 60 s | the token is a fixed header of the connection of a turn |
| OA-6 | The state of a login starts with the tenant key, as in Python | the callback may arrive at another pod or after a restart; the key alone selects nothing |
| SK-6 | `GITHUB_TOKEN` is not used for a tenant | it would open the private repositories of the operator to every tenant |

## 2. Who calls whom

```text
SkillRequestHandler --(SkillMethods)--> HubSkillMethods, OnlineSkillMethods, SourceSkillMethods   --> SkillStore.install
                                        KnowledgeSkillMethods, RebuildSkillMethods --> SilentAgentRun --> AgentServerHandler.chatApart
McpRequestHandler --> McpPackageRequests --> McpMarket               (hub, sources, files, installation records)
                                         --> McpPackageConnections   (state.json, credentials, skills) --> McpCliDriver, McpOAuth
TurnEquipmentResolver --> McpPackageConnections.servers, .skillDirectories
EnterpriseWorkspace.syncPrebuiltSkills --(PrebuiltSkillDownload)--> SourceSkillMethods
```

## 3. Known limits

- A connector address of a tenant may point to the internal network, as for servers registered by hand: internal MCP servers are a normal
  use. Restrict the network of the pods if tenants are not trusted.
- `mcp.show` of a preset connector lists no tools.
- A turn that runs longer than the remaining life of an OAuth token gets a 401 from then on; the next turn has a new token.

- A package login that is not finished when the server restarts has to be started again when its package was only `connecting`.
- `mcp.wait_auth` over HTTP ends after 110 s; the WebSocket waits as long as the gateway.
- The command sandbox does not contain the programs of `cli` connectors nor the saved tokens, so scripts of connector skills that need
  them fail. Connecting works; using them from `bash` is a decision about the sandbox.
- The gateway has no enterprise route for `mcp.oauth.start`, `skills.create_from_knowledge`, `skills.rebuild` and `skills.swarmskillshub.*`.
- Two pods that start the rebuild of one skill in the same moment both run the agent; one result is applied.
