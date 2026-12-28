# 167 Connector store, skill markets and generated skills (phase three)

| Field | Value |
|---|---|
| Work item | Continues phase two of issue [#167](https://gitcode.com/openJiuwen/agent-runtime-java/issues/167) (issue tracker), see [167-skills-mcp](../167-skills-mcp/spec.md) |
| Base | `feat-workswarm` at `b04110c5` plus the alignment changes of 2026-12-28 |
| Behaviour reference | [jiuwenswarm](https://gitcode.com/openJiuwen/jiuwenswarm) `f30533dc` and [agent-gateway](https://gitcode.com/openJiuwen/agent-gateway) `0aca99c` (code repositories, read on 2026-12-28) |
| Cases | [jiuwen-test](https://gitcode.com/openJiuwen/jiuwen-test) (code repository), `jiuwenswarm_gateway` at `a03921c`, `swarm-ee` at `517b988` |
| Status | Implemented on 2026-12-28 and merged with `c9428d7b` (style cleanup), awaiting review |

## Goal

The pages "connector store" and "skill market" of the official WebUI work against the Java server, and a user can turn a document into a
skill, rebuild a skill and log in to a connector with OAuth. The 136 personal cases that failed for a missing function were the measure.

## Scope: 28 methods

| Function | Methods |
|---|---|
| Connector store | `mcp.list` and `mcp.show` for packages, `mcp.install`, `mcp.import_local`, `mcp.sources.providers`; `mcp.uninstall`, `mcp.connect`, `mcp.disconnect`, `mcp.cancel_connect`, `mcp.save_credentials` for packages; `mcp.wait_auth` for command line connectors |
| OAuth | `mcp.oauth.start`, the callback the gateway forwards as `command.mcp` with `action: oauth_callback`, renewal and revocation of tokens |
| Skill market | `skills.teamskillshub.info`, `.search`, `.install`, `skills.swarmskillshub.recommend`, `.detail` |
| Online search | `skills.online_search.search`, `.install`; `skills.clawhub.get_token`, `.set_token`, `.search`, `.download`; `skills.skillnet.search`, `.install`, `.install_status` |
| Skill sources | `skills.source.providers`, `.search`, `.install`, `skills.updates.check`, `skills.update`; prebuilt skills that name a source |
| Document to skill | `skills.create_from_knowledge` |
| Rebuild | `skills.rebuild`, `skills.rebuild_status` |

## Non-goals

| Not done | Why |
|---|---|
| Publishing (`skills.teamskillshub.publish`, `.delete`, `.init`, `.validate`, `.pack`, `assets.*`) | writes to a public hub; not requested |
| Git marketplaces (`skills.marketplace.*`, `skills.install`) | the market page of the WebUI does not use them |
| `skills.skillnet.evaluate` | a model run that rates a skill; not requested, no case |
| Skill packs (a package with several skills) | off by default in Python; the install answers as Python does with the function switched off |
| Skill evolution, retrieval and graph | other functions; `skills.rebuild` only consumes experience that exists in `evolutions.json` |
| Command line and `stdio` connectors for a tenant of the enterprise edition | rule MC-8: they would run with the rights and the secrets of the server process |
| `mcp_app.*`, plugin packages | other pages |

## Rules

- **R-1 Same answers.** Fields, codes and texts are those of the Python kernel, because WebUI, gateway and cases read them.
- **R-2 Untrusted packages.** Everything that comes from a hub is untrusted: hosts from an allow list also after a redirect, size limits
  while reading, checksum when given, no entry outside the target, no links.
- **R-3 Secrets.** Tokens are stored encrypted, never logged and never returned. OAuth uses PKCE and a random state that is used once.
- **R-4 Nothing half done.** An installation is complete or has changed nothing.
- **R-5 Tenants.** Files, tokens, jobs and logins belong to the tenant of the request. A callback finds its tenant through the state only.
- **R-6 Shared files.** `state.json`, `skills_state.json` and the package directories have the format of the Python kernel; unknown keys stay.

## Parts

```text
agent-service-e2a      routes, HTTP paths, executors
adapters-agentcore     harness.hub         HubAccess (hub API), ArtifactDownloads (download rules, unpacking)
agent-service-server   server.mcp          McpPackages (manifests), McpMarket (store), McpPackageConnections (connect),
                                           McpCliDriver (programs), McpOAuth (login)
                       server.skill        SkillStore.install (one transaction for every origin), SkillMethods (extension point)
                       server.skill.market HubSkillMethods, OnlineSkillMethods
                       server.skill.source SourceSkillMethods
                       server.skill.generate KnowledgeSkillMethods, RebuildSkillMethods
                       server.agent        SilentAgentRunner (agent run without a conversation)
```
