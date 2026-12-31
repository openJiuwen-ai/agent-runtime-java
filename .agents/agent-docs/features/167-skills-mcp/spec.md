# 167 Skills and MCP in conversations (phase two)

| Field | Value |
|---|---|
| Work item | Phase two of issue [#167](https://gitcode.com/openJiuwen/agent-runtime-java/issues/167) (issue tracker), non-requirement N1: `skills.*`, `mcp.*` and connectors are "phase two, evaluated per function" |
| Base | `feat-workswarm` at `989f0015`; merged with `d45821d9` (enterprise edition) on 2026-12-25; aligned with the cases of [jiuwen-test](https://gitcode.com/openJiuwen/jiuwen-test) (code repository; branches `jiuwenswarm_gateway` at `a03921c`, `swarm-ee` at `517b988`) on 2026-12-28 |
| Behaviour reference | [jiuwenswarm](https://gitcode.com/openJiuwen/jiuwenswarm) `d4ac17c2` and [agent-gateway](https://gitcode.com/openJiuwen/agent-gateway) `9874ef3a` (code repositories, read on 2026-12-23) |
| Status | Implemented on 2026-12-23, awaiting review |

## Goal

With the official WebUI and gateway unchanged, a user of the Java AgentServer can:

1. manage skills: import a zip package, list, inspect, enable, disable and delete skills;
2. ask the agent to create a skill in a conversation and save it with one click;
3. register MCP servers (the WebUI calls them connectors) and switch them on for a conversation.

## What existed before

| Capability | State at `989f0015` |
|---|---|
| Loading skills into the agent | present: `SkillUseRail` over `<data>/skills` |
| Managing skills | none: every `skills.*` call answers `METHOD_NOT_FOUND` |
| `chat.send` fields `skills`, `metadata.scene`, `mcp` | ignored |
| MCP in the agent | `HarnessOptions.addMcp` exists; the AgentServer never calls it |
| Downloads of files the agent sends | `download_url` carries no token, so the WebUI's file server refuses it |

## Scope: 20 methods

| Family | Methods |
|---|---|
| Skills (9) | `skills.list`, `skills.get`, `skills.files.list`, `skills.files.get`, `skills.toggle`, `skills.import_upload`, `skills.import_local` (token form only), `skills.uninstall`, `skills.uninstall_batch` |
| MCP (9) | `mcp.list`, `mcp.show`, `mcp.register_custom`, `mcp.connect`, `mcp.cancel_connect`, `mcp.disconnect`, `mcp.delete_custom`, `mcp.uninstall` (same as delete for a custom server), `mcp.save_credentials` |
| Read only (1) | `skills.versions.list`: the versions the Python kernel archived; `skills.get` accepts such a version |
| Always empty (1) | `plugin_packages.list`: the WebUI calls it by itself on these pages and reports an error otherwise |

The product has about 90 methods in these families. The selection follows what the official WebUI calls for the three goals. All 20
work over WebSocket; `skills.uninstall_batch` and `plugin_packages.list` have no HTTP path, because the gateway has no route for them.

`chat.send` additionally honours `skills`, `metadata.scene`, `metadata.target_skill`, `metadata.target_skill_type` and `mcp`.
`session.create`, `session.list` and `session.get_metadata` additionally return `session_equipment`, once a message has set it.

## Non-goals

The rows marked with (3) were added later by [phase three](../167-connector-store-skill-markets/spec.md).

| Not done | Why | Owner |
|---|---|---|
| Skill hubs, marketplaces, remote skill download and verification (3) | agent-core-java issue #317 and PR #604 | agent-core-java |
| Capability grants, tool-group management | issue #159 | CapabilityService |
| Skill evolution, graph, retrieval, creating versions, packs, team skills | separate functions of the Python product | later phases |
| `skills.create_from_knowledge` (menu item "document to skill") (3) | a silent agent run, not creation in a conversation; the menu item keeps failing | later phase |
| Packaged connectors, connector hub, OAuth login (3) | needs OAuth support in agent-core-java, which has none | later phase |
| `session_equipment.defaults.*` | the WebUI hides the control when it fails | later phase |
| Enterprise upload (`file.import_url`, approval) | needs object storage and the Manager | later phase |
| Enterprise download of a delivered file from its card | the enterprise gateway accepts only `verified_asset_v1` tokens, which the Python registry issues. Saving a created skill is not affected | later phase |
| `dynamic_token_url`, `ssl_verify`, `server_tls_verify` of an MCP server | kept in `state.json` for the Python kernel, without effect in Java | later phase |
| Running scripts bundled in a skill from `bash` | the sandbox does not mount the skills directory; changing that is a sandbox decision | open question |

## Requirements

- **FR-1 Import.** A zip with one skill is validated and installed atomically. A name conflict is an error with code
  `SKILL_ALREADY_EXISTS`; the uploaded file survives it, because the WebUI repeats the call with `overwrite: true`.
- **FR-2 Safety of import.** No entry may leave the target directory; symbolic links are not created. Limits: 50 MiB packed,
  100 MiB unpacked, 32 MiB per file, 5000 files, depth 20.
- **FR-3 Disable.** A disabled skill is neither listed to the model nor readable through `skill_tool`, from the next turn on.
- **FR-4 Create.** The agent drafts a skill in the workspace, packages it with `package_skill` and delivers it with
  `send_file_to_user`. Only the user's click on Save installs it (`skills.import_local`). It is usable from the next message.
- **FR-5 MCP in a conversation.** The servers named in `chat.send.mcp` are available in that turn. The selection is stored on
  the session: an absent field keeps it, an empty list clears it. It is stored once the agent of the turn is built, so a selection
  whose server cannot be reached does not replace the last working one.
- **FR-6 Isolation.** A server selected in one session is not visible in another, nor in another tenant.
- **FR-7 Failure.** A selected, connected server that cannot be reached fails that turn before the model runs, with the text
  `Requested MCP capability unavailable: <names>`, as in Python. It never affects other sessions. Unknown or disconnected names
  are ignored and logged. When the failing turn is the answer to an approval, the approval is used up and the user has to ask again.
- **FR-8 Secrets.** `${VAR}` references stay literal in `state.json`. Token values are stored encrypted, are never logged and are
  never returned by an RPC. For an enterprise tenant, a reference is filled from the saved credentials only, never from the
  environment of the server process, and `stdio` servers are refused: the child process would run outside the command sandbox and
  inherit that environment. Python allows both.
- **FR-6a Isolation of templates.** The MCP servers of an enterprise template are visible to the agents of its tenant and instance only.
- **FR-9 Compatibility.** Existing interfaces stay unchanged; new ones are added beside them. Personal edition shares skills and MCP definitions with
  the Python kernel; unknown keys in shared files are preserved.
