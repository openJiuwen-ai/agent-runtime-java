# Skills and MCP servers in AgentServer conversations

This page is for operators and developers of the Java AgentServer (`agent-service-server`). It explains where skills and MCP servers
are stored, what has to be configured next to the gateway and the WebUI, and what this version does not do. The WebUI calls an MCP
server a "connector"; both words mean the same thing here.

## Skills

A skill is a directory with a `SKILL.md`. Its YAML header has a `name` and a `description`; the model sees both in every
conversation and reads the rest of the file only when it uses the skill.

| Directory | Content |
| --- | --- |
| `<data>/profile/agent/workspace/skills` | Skills managed on the skills page. The Python kernel uses the same directory. |
| `<data>/profile/profile_<tenant>/agent/workspace/skills` | The same for a tenant of the enterprise edition. |
| `<data>/agent/skills-java` | The builtin skill behind "Create via chat". It is written at every start; do not edit it. |
| `<data>/skills` | Skills copied there by hand. They are used by every tenant, and the skills page cannot delete them. |

When two directories hold a skill of the same name, the builtin one wins, then the managed one.

- **Import.** The WebUI uploads a zip with one skill. Limits: 50 MiB packed, 100 MiB unpacked, 32 MiB per file, 5000 files.
- **Create in a conversation.** The agent writes a draft into the workspace, packages it with the tool `package_skill` (at most 4 MiB)
  and sends it as a file card. The skill is installed only when the user clicks Save on that card.
- **Switch off.** A skill that is switched off is hidden from the model from the next message on.

- **Markets.** The skills page searches and installs from SwarmSkills Hub, ClawHub and SkillNet (skills in GitHub repositories). Packages
  with several skills are refused.
- **From a document.** "Document to skill" lets the agent write a skill from an uploaded text (UTF-8 or GB18030, up to 1 MiB) or Word file
  (`.docx`), or from a public web page. PDF files are refused. It takes as long as the model needs, at most 30 minutes.
- **Rebuild.** A skill with collected experience (`evolutions.json`) can be rewritten by the agent in the background. The installed skill is
  replaced only when that succeeds.
- **Sources (enterprise edition).** An administrator configures sources of the type `swarm-skill-hub` in the Manager; users search, install
  and update from them. Prebuilt skills can come from a source, too. A skill of a source need not have a `description`.
- **Own entries.** Further entries of the YAML header appear in the skill list. An entry with the name of a field of the server is left out.

A change applies to the next message of every conversation. No restart is needed.

## MCP servers

| File below `<data>/profile/agent/workspace/mcp` | Content |
| --- | --- |
| `state.json` | Definitions and states, shared with the Python kernel. A `${NAME}` reference stays a reference in this file. |
| `credentials-java/` | Tokens, encrypted with AES-256-GCM. The key is `master.key` in the same directory, so protect and back up the directory as a whole. Tokens saved in the Python kernel have to be entered once more. |

- **Put a token into a `${NAME}` reference**, for example the header `Authorization: Bearer ${MY_TOKEN}`. A token typed directly into a
  header or an address is stored in `state.json` as it is. In an address, a reference is allowed only in the query (`?key=${NAME}`),
  because the rest of the address is written to the log.
- **Where a reference gets its value:** from the saved credentials, then the environment of the process, then `<data>/config/.env`. For
  a tenant of the enterprise edition only the saved credentials count.
- **Per conversation.** A server is used only in conversations that switched it on. The choice is remembered with the conversation.
- **No approval.** The tools of a connected server run without asking the user, as in the Python kernel. Connect only servers you
  trust.
- **Time limits.** A `stdio` server has 100 seconds to start, because the first `npx` start downloads the package. Connecting to a remote
  server and every tool call have 30 seconds. `timeout_s` of the server replaces these limits, up to 600 seconds.
- **Idle connections** are closed after 30 minutes and opened again by the next message that needs them.
- **Server down.** A message that needs a connected but unreachable server fails with
  `Requested MCP capability unavailable: <name>`. Other conversations are not affected.
- **Enterprise edition.** `stdio` servers are refused, because the process would run outside the command sandbox.

## Connector store

| File below `<data>/profile/agent/workspace/mcp` | Content |
| --- | --- |
| `mcp_hub/`, `mcp_local/` | Packages installed from the store and uploaded ones. `mcp_builtins/` is read when the Python kernel created it. |
| `hub_state.json` | Which package came from which asset of the hub. |
| `skills/<package>/` | Skills of a package. They are offered to the agent while the package is connected. |

- **Kinds of packages.** Remote servers, `stdio` servers, command line programs and packages that contain skills only. The last but one and
  `stdio` run programs with the rights of the AgentServer process, so a tenant of the enterprise edition cannot connect them.
- **Runtimes.** `stdio` and command line packages need what they are written for, usually Node.js with `npx` and `npm`, or Python with `uvx`
  or `pip3`, in the `PATH` of the AgentServer process.
- **Login.** Tokens are entered in the dialog of the page. A command line program or an OAuth server opens its login page in the browser.
  OAuth tokens are renewed automatically and revoked when the connector is disconnected.
- **Command line programs in a conversation.** The page can show such a connector as connected although the agent cannot use it: commands of
  the agent run in a sandbox that does not contain programs from the home directory nor their logins.

| Setting | Meaning |
| --- | --- |
| `TEAM_SKILLS_HUB_BASE_URL` | Address of the hub, default `https://swarmskills.openjiuwen.com`. |
| `TEAM_SKILLS_HUB_USER_TOKEN`, `TEAM_SKILLS_HUB_SYSTEM_TOKEN` | Login to the hub, optional. |
| `TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS` | Hosts packages may be downloaded from, comma separated; replaces the default list. |
| `TEAM_SKILLS_HUB_TIMEOUT` | Seconds for a request and, from 30 on, for a whole download. |
| `GITHUB_TOKEN` | Raises the limit of 60 requests per hour that GitHub sets for SkillNet installations. |
| `JIUWENSWARM_GATEWAY_INTERNAL_TOKEN` | Set the same secret for gateway and AgentServer. Without it, any client that reaches the WebSocket of the AgentServer can send the callback of an OAuth login; it still needs the secret state of that login. |

The values are read from the environment of the process, then from `<data>/config/.env`.

## Settings shared with the Python WebUI

| Setting | Why |
| --- | --- |
| `JIUWENSWARM_FILE_DOWNLOAD_SECRET`, the same value of at least 32 characters for AgentServer, WebUI and gateway | It signs the links of files the agent sends. Without a common secret, downloads are refused. Without the variable, all processes must share the file `config/.file_download_secret`; set `JIUWENSWARM_DATA_DIR` for all of them when the data directory is not the default. |
| The same temporary directory (`TMPDIR`, `java.io.tmpdir`) for AgentServer and WebUI | The WebUI stores an uploaded skill below it, and AgentServer accepts uploads from there only. Otherwise an import fails with `SKILL_UNSAFE_PATH`. |

Do not change skills or MCP servers in the Python kernel and in the Java AgentServer at the same moment: the shared files stay intact, but
one of the two changes can be lost.

## Not in this version

- Skill packs, team skills, collecting experience for a skill, publishing to a hub, Git marketplaces.
- OAuth login, "document to skill" and rebuild in the enterprise edition: the gateway has no route for them yet.
- Skill upload in the enterprise edition, which needs the method `file.import_url`, and the download button of file cards there.
- Running scripts of a skill with `bash`: the command sandbox does not contain the skills directories.
- `dynamic_token_url`, `ssl_verify`, `server_tls_verify` and `cwd` of an MCP server. A `stdio` server with a `cwd` is not started.

The scope and the reasons are recorded in `.agents/agent-docs/features/167-skills-mcp/` and
`.agents/agent-docs/features/167-connector-store-skill-markets/`.
