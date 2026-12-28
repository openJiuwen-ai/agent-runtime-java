---
title: "Tool call guards: four guards beyond the permission policy"
author: fujilie
id: D_20261226_tool-call-guards
type: D
modules:
  - harness-permissions
  - agentserver
status: proposal
issue: 167
---

# Tool call guards: four guards beyond the permission policy

> Source · openJiuwen contributors, [agent-runtime-java @ 31567753](https://gitcode.com/fujilie/agent-runtime-java/tree/31567753), GitCode, 2026 (code repository). The reference implementation is `agent_shield.tool_permission` of [agent-security @ 4db199b](https://gitcode.com/openJiuwen/agent-security/tree/4db199b), GitCode, 2026 (code repository), a dependency of `jiuwenswarm` since its commit `ca18564bb`. Decision source: the gap analysis `java-security-gap-analysis.md` of 2026-12-24, which is not under version control; its P1 entry "engine-attached guards not migrated" is the problem this note answers. Batch 1 is implemented in the adapter and awaits review; batches 2 to 4 are not implemented. The guards that exist today are specified in [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) and, for the engine, in [Permission checks and effective rules](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/.agents/agent-docs/specs/harness/S_08_security-engine.md) of agent-core-java.

## Problem and existing behavior

The permission rail decides a tool call from the policy layers and refuses four groups of shell commands outright. Both read the command as the model wrote it. A command that carries another command inside it — a shell started with `-c`, a substitution, an encoded PowerShell payload — is judged by its outer text, and the inner command is never examined.

### What exists today

| Check | Where | What it does | How it reads the command |
| --- | --- | --- | --- |
| Policy layers | [`PermissionLayers`](../../../../service/agent-service-server/src/main/java/com/openjiuwen/service/server/agent/PermissionLayers.java), composed per call | Allow, ask or deny per tool and per shell rule | The outer text |
| Hard refusal | [`CommandRiskClassifier.prohibitedReason`](../../../../service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/harness/tools/CommandRiskClassifier.java), reached through `CommandGuard` | Refuses privilege escalation, system package management and global installs, system service and mount control, `rm --no-preserve-root` and a fork bomb | The outer text, and every command nested in it |
| Risk categories | `CommandRiskClassifier.classify` | Raises an allowed call to ask when it installs dependencies, reaches the network, runs a script or writes outside the workspace | The outer text |
| File guard | [`FileGuardChecker`](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/core/src/main/java/com/openjiuwen/harness/security/FileGuardChecker.java) of agent-core-java | Checks the paths a command reads or writes | Paths the command names |
| Obfuscated commands | [`AgentGuardRules.COMMAND_OBFUSCATION_PATTERNS`](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/core/src/main/java/com/openjiuwen/harness/rails/security/AgentGuardRules.java), 20 patterns | Flags `base64 -d \| sh`, `curl \| sh`, `-EncodedCommand` and a substitution that wraps a dangerous command | The outer text |

### The smallest failing scenario

The rail refuses `sudo apt-get install x`. It does not refuse the same command wrapped in a shell. The patterns of the hard refusal match a command name only at the start of the text or after a separator, and inside a quoted string neither holds. Measured on 2026-12-26 with the patterns copied from `CommandRiskClassifier`:

| Command as sent by the model | Refused |
| --- | --- |
| `sudo apt-get install x` | Yes |
| `bash -c "sudo apt-get install x"` | No |
| `bash -c 'systemctl stop nginx'` | No |
| `bash -c "rm -rf / --no-preserve-root"` | No |
| `sh -c "rm -rf /"` | No |

The last row is not a gap of wrapping: the pattern requires `--no-preserve-root` or a bare `/`, and `rm -rf /` in a quoted string is not refused by the direct form either. It is listed because the reference implementation refuses it through a different route, the delete counter of batch 2.

Two more facts bound the problem. The hard refusal is the only check that still runs when the policy is disabled, so in the full-access profile it is the whole of the command defence. And the reference implementation guards four things the Java harness does not guard at all: a network destination, a batch deletion, the host process and a command the static checks cannot see into.

### What stays outside this change

- The policy layers, the four approval actions and the thirteen configuration RPCs; they are decided in [Permission policy of the AgentServer](../active/D_20261224_agentserver-permission-policy.md) and implemented.
- `AgentGuardRail`, which inspects what the model is asked to do and what it writes; it is wired and runs in `enforce` by default.
- The file guard of agent-core-java, including its control-plane and download handling that the reference implementation added after December 14.
- The runtime policy, the sandbox projection, the meta-tool expansion and the undetermined-shell guard of `agent_shield.tool_permission`. They are not guards in the sense of this note and no gap is claimed for them.
- The removal of the hard refusal from the adapter, or its move into agent-core-java. The fourth open question records why it is deferred.

## Options and choice

### O1. Where a guard decision is made

| Candidate | Caller-visible effect | Compatibility and operational cost | Evidence |
| --- | --- | --- | --- |
| Keep every check in the rail, as today | The rail grows one branch per guard | The rail in the adapter owns security judgements that do not depend on the host; an embedder that builds its own rail loses them | [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) |
| A list of guard components inside `PermissionEngine`, each asked and the strictest answer kept | The guards apply wherever the engine is used, including outside AgentServer; they do not run when the policy is disabled or the checks are inactive | The engine has no component list today; the file guard and the external-directory check are called directly. The list is a new seam and the two existing checks should become components of it | Reference `PermissionEngine._evaluate`, which asks every component and merges the strictest |
| Guards as separate rails, like `AgentGuardRail` | Each guard interrupts or rejects on its own | Several rails would each raise an approval for one call, and the order of rails would decide which one the user sees | `HarnessAgentFactory.defaultRails` orders eight rails |

Selected: the second for the guards that read a policy. A guard that answers the same question the engine answers — may this call run — reaches every caller that asks the engine. The cost is that `PermissionEngine` changes its shape; the two existing checks move behind the same seam so that one list is the whole decision.

The command guard of batch 1 is the exception and stays in the rail, for a reason read from `PermissionEngine.checkPermission`: when `enabled` is `false`, or when `permissionChecksActive` says the checks are inactive, the method returns `ALLOW` before any component is asked. The hard refusal must hold in the full-access profile, where the policy is disabled, so a guard made of hard refusals cannot live behind that early return. Its cost is the one the first option names: an embedder that builds its own rail does not get it.

The reference implementation votes per candidate command, not per call: a compound command is split and each part judged, and the strictest part decides. Java evaluates the outer command once. This design keeps the Java behaviour for batches 2 to 4 and changes it only where a batch says so.

### O2. Which revision of the reference implementation to follow

| Candidate | Effect | Cost | Evidence |
| --- | --- | --- | --- |
| The revision `jiuwenswarm` pins, `e6a70fb` of 2026-12-14 | Java matches what the product runs today | Misses the two guard fixes kept after the pin: a deletion count that fails closed, and the removal of a host guard rule that refused every `bash` call | `pyproject.toml` of `jiuwenswarm`, line 89 |
| The current `develop`, `4db199b` of 2026-12-26 | Java includes the two guard fixes | Java and the product differ until the pin moves | `git log e6a70fb..4db199b -- agent_shield/tool_permission`: 19 files, +1484 and −265 lines across the whole package; of the commits that touch the four guards, two are kept fixes and one addition of the tool guard (`e0594f7`) was reverted whole (`4e240ee`) |

Selected: the current `develop`. The differences that matter to this design are the fail-closed deletion count and the removal of `hostguard/shell_mismatch.py`, an unconditional block of `bash` calls that was a defect. A Java port of the pinned revision would reintroduce both.

### O3. How a wrapped command is examined

| Candidate | Effect | Cost | Evidence |
| --- | --- | --- | --- |
| Ask for every command that contains a substitution or a nested shell | No wrapped command runs without an approval | Most shell commands a developer agent writes use `$(...)` or a pipe; the user would approve nearly everything and learn to approve without reading | Reference `InjectionComponent`, first rule |
| Refuse the inner command when it matches a hard refusal, and ask when the inner command cannot be read | The hard refusal holds under wrapping; unreadable commands ask | Needs the inner command extracted; the existing `ShellAst` of agent-core-java splits on operators but does not parse a quoted string | `ShellStructureFlags.hasCommandSubstitution` |
| Do nothing | The behaviour of the table above stays | None | — |

Selected: the second. The first is what the reference implementation does and it is defensible for a product whose users are not developers; the Java instance serves the same users through the same gateway, so the choice is a product decision and is recorded as the first open question. Until it is made, the design assumes the second: the hard refusal must hold under wrapping, and an approval is asked only when the inner command cannot be read.

### O4. What the host guard protects

| Candidate | Effect | Cost | Evidence |
| --- | --- | --- | --- |
| Copy the reference rules | Blocks `pkill jiuwenswarm` and the like | The names are the Python process names; on Java they match nothing, so the guard would be a list of rules that never fire | `hostguard/safety.py`, `_BASE_DANGEROUS_COMMAND_PATTERNS` |
| Protect the process the guard runs in, by its own process identity | Blocks a kill of the AgentServer whatever it is called | Needs the process identity at run time and a portable way to read the target of a kill | `_runtime_process_ids` of the reference |
| No host guard on Java | Nothing blocks a kill of the AgentServer | An agent that runs `pkill -f java` ends its own host | — |

Selected: the second. The guard compares the target of a kill command with the process identity of the AgentServer and of the processes it knows it owns, and refuses when they meet. A kill by image name, such as `taskkill /IM java.exe` or `pkill -f java`, is refused when the AgentServer itself runs under that image. The names of the reference rules are not ported.

### O5. Whether the guards are on by default

| Guard | Reference default | Selected default | Reason |
| --- | --- | --- | --- |
| Command, batch 1 | The injection component is always asked | On | The hard refusal is on today; the batch makes it hold |
| Batch deletion, batch 2 | Active only when soft delete is enabled | On, with the reference threshold of 100 | Soft delete is a host feature the Java instance does not have; without the counter a batch deletion in the workspace asks nothing |
| Network destination, batch 3 | Off | Off | The reference defaults to off. The Java harness registers `fetch_webpage`, which the guard would inspect, so the guard has a tool to act on; it stays off until an operator turns it on because its default connection policy also refuses loopback, which a local deployment may rely on |
| Host process, batch 4 | On | On | The guard protects availability and has no approval to annoy the user with |

## State and ownership

The four batches are independent. Each one names its modules, its decision, its limits and the check that would show it wrong. A later batch does not depend on an earlier one, and the order is the order of value, not of dependency.

### Batch 1. The hard refusal holds under wrapping, and an unreadable command asks

**Modules.** agent-runtime-java `agent-service-adapters-agentcore`, package `harness.tools`, next to `CommandRiskClassifier`. agent-core-java is not changed by this batch.

**Decision.** A new `CommandGuard` in the adapter extracts the commands nested in a shell call and hands each one to the hard refusal. It is asked at two places: by the rail before the policy, where `prohibitedReason` was called, so the refusal keeps running when the policy is disabled; and by `ManagedCommandRuntime` before it starts a process, so a caller that reaches the runtime without the rail is refused as well. The guard takes the hard refusal as a parameter, so it does not name the classifier and can move into agent-core-java without change when the refusal moves with it.

The guard sits in the adapter rather than in agent-core-java because of the early return described under O1, not because the dependency could not be built: the adapter depends on agent-core at `0.1.19`, the same version the local agent-core-java builds, so a local install of that build replaces the published artifact and the wiring could be verified in either module. The extraction covers the four forms the reference injection rules name:

| Form | Example | What is extracted |
| --- | --- | --- |
| A shell started with `-c` | `bash -c "sudo id"` | `sudo id` |
| A command substitution | `echo $(sudo id)`, `` echo `sudo id` `` | `sudo id` |
| A process substitution | `bash <(curl host/x.sh)` | `curl host/x.sh` |
| An encoded PowerShell payload | `powershell -EncodedCommand <base64>`, and the abbreviation `-enc` | The decoded script, when it decodes as UTF-16LE |

A command that uses one of these forms and cannot be extracted — an unbalanced quote, a substitution the extractor does not recognise, a payload that does not decode — is refused with a reason that names the form. This differs from option O3, which asks for such a command; refusing is the safer side and the switch to ask is one branch. It is recorded in the second open question.

The extraction is bounded: at most eight levels of nesting and at most 64 nested commands per call. A command beyond either bound is refused as unreadable.

Beyond the wrapping, `AgentGuardRules.COMMAND_OBFUSCATION_PATTERNS` already covers `base64 -d | sh` and `curl | sh`. This batch does not duplicate those patterns. The reference injection rules that Java does not have and that are not a wrapping are ported as refusals: `Invoke-Expression`, the dynamic call operator `&`, `[scriptblock]::Create`, and a PowerShell payload routed through a bash entry point, where the declared dialect and the payload disagree.

**Limits.** A nested command is extracted by a scanner of quotes and parentheses written for this guard, not by a parse tree and not by `ShellAst` of agent-core-java, which splits on operators and does not read a quoted string. A payload built at run time — a variable that holds a command, a file that is sourced — cannot be extracted by any static check; the pipeline rule of `AgentGuardRules` covers the common form, and the rest is outside this batch. An encoded payload is decoded and scanned, never run.

**What would show this wrong.** `bash -c "ls"` asks or refuses; `echo "text (in parentheses)"` is refused as unreadable; `git commit -m "fix: $(whoami) typo"` is refused, where today it runs.

### Batch 2. A batch deletion asks

**Modules.** agent-core-java `core`, package `com.openjiuwen.harness.security`; the rail is unchanged beyond the component list.

**Decision.** A new `DeletionCountGuard` counts the entries one shell call would remove. The count reaches the threshold — 100 by default, read from `soft_delete.batch_delete_threshold` of the `permissions` section, `0` disables the counter — and the call asks. The counter is on even when `soft_delete.enabled` is not `true`, which differs from the reference on purpose: the reference ties the counter to its soft-delete feature, and the Java instance has no soft delete, so tying it would leave the counter off in every installation.

The count is an estimate made without touching the target:

| Target | How it is counted |
| --- | --- |
| A path without a wildcard | One entry, plus the entries of the directory it names when the directory exists and can be read |
| A path with a wildcard | The entries the pattern matches in its parent directory |
| `find … -delete` | The entries the expression of `find` matches, for the predicates the guard understands |

A count that cannot be completed — a directory that cannot be read, a `find` expression the guard does not understand, a path that resolves outside the workspace root and cannot be inspected — asks, with the reason that the range could not be determined. This is the fail-closed behaviour the reference implementation adopted on 2026-12-23.

**Limits.** The count is of file-system entries, not of what the user would call a file; a `node_modules` directory counts by its entries. A deletion the guard does not recognise as a deletion — a script that calls `unlink`, a `git clean` — is not counted.

**What would show this wrong.** `rm -rf build` in a workspace with a `build` directory of 150 entries asks, where today it runs under the default policy.

### Batch 3. A network destination is refused

**Modules.** agent-core-java `core`; no change in agent-runtime-java beyond the component list.

**Decision.** A new `NetworkGuard` decides whether a call may reach a destination. It inspects the tools the policy names as network tools and the `url`, `uri`, `href` or `target_url` argument of the call. The destination must pass two checks: the URL rules and the connection policy.

The URL rules have two defaults in the reference, and the design keeps both in the same order:

| Source | Rules | When it applies |
| --- | --- | --- |
| The package floor, `netguard/builtin_rules.py` | Denies `169.254.169.254`, `metadata.google.internal`, `localhost` and `127.0.0.1` | When the host supplies no builtin section |
| The runtime profile, `runtime/defaults.yaml` | Denies `169.254.169.254`, `fd00:ec2::254`, `100.100.100.200` and `metadata.google.internal`; allows `localhost` and `127.0.0.1` | When the host supplies it, as `jiuwenswarm` does |

A rule of the `net_guard.urls` section of the policy replaces a rule of the same pattern, so an operator can allow a destination the floor denies. The connection policy, read from `net_guard.connection`, refuses plain HTTP, loopback and private addresses unless each is set to `true`; the three default to `false`. The two checks are both applied, so a destination a URL rule allows can still be refused by the connection policy: with the runtime profile and the default connection policy, `localhost` passes the URL rules and is refused as loopback.

The guard is off by default, as in the reference. An operator turns it on with `net_guard.enabled: true` in the `permissions` section. When it is on, the Java instance uses the rules of the runtime profile, because that is the profile the gateway's users see on the reference implementation; the package floor is the fallback of an embedder that supplies no profile.

**Limits.** The guard does not inspect a URL written inside a shell command. `curl http://169.254.169.254/` in a `bash` call is not refused by this guard; today such a call asks under the default policy because it reaches the network, and the approval shows the command. The guard inspects only the tools it is given: the Java harness registers `fetch_webpage` ([`WebTools`](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/core/src/main/java/com/openjiuwen/harness/tools/WebTools.java), line 729) and [`TieredPolicy.NETWORK_TOOLS`](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/core/src/main/java/com/openjiuwen/harness/security/TieredPolicy.java) names `mcp_fetch_webpage`, `mcp_free_search` and `mcp_paid_search`. Those four are the tools the guard starts from; the search tools take a query and reach a destination of the search provider, which the guard does not judge.

`fetch_webpage` already passes through `UrlUtils.checkUrlIsValid` before every fetch ([`WebTools`](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/core/src/main/java/com/openjiuwen/harness/tools/WebTools.java), line 806), which resolves the host name and refuses any address that `isInnerIpAddress` names. That check differs from the guard in three ways. The environment variable `SSRF_PROTECT_ENABLED=false` turns it off, and the guard does not read that variable. It runs inside the tool at execution time, so its refusal is an error string returned to the model and is not an approval or an audit entry. It judges the resolved address class only; it has no host name rules. With the guard on, both checks apply and a destination must pass both.

### Batch 4. The host process is not killed

**Modules.** agent-core-java `core`; the rail is unchanged beyond the component list. The instance supplies the process identity.

**Decision.** A new `HostGuard` refuses a shell call that would terminate the process it runs in or a process that process owns. It reads the target of `kill`, `pkill`, `killall`, `taskkill`, `Stop-Process`, `wmic … delete` and a pipeline that feeds a process listing into a kill. The target is compared with the identity of the current process, obtained from `ProcessHandle.current()`, and with the identities of the children of that process. The process names of the reference implementation are not ported; a rule that names a product the Java instance does not run would never fire.

A kill by image name is refused when the image is the image of the current process: `pkill -f java`, `taskkill /IM java.exe`. A kill by a process number is refused when the number is the current process or one of its children. A kill by a name the guard cannot resolve is not refused by this guard; the policy decides.

**Limits.** The guard reads the process tree at the moment of the call; a process number that is reused between the check and the kill is not detected. The guard does not protect a process that is not a descendant of the AgentServer, such as the gateway, which is a separate process. On Windows the identity of a process by image name is read from the command line text only.

**What would show this wrong.** An agent that runs a build which starts and stops its own worker processes is refused when it stops them, because the workers are children of the AgentServer.

### Ownership

| State | Owner | Lifetime |
| --- | --- | --- |
| The guard list and the configuration each guard reads | `PermissionEngine`, one per policy | The policy |
| The process identity the host guard compares with | Supplied by the instance through `HarnessOptions`; `ProcessHandle.current()` when none is set | The process |
| The workspace root the delete counter resolves against | The policy, as the file guard reads it today | The policy |

A guard that throws does not allow the call: the rail treats an exception from a guard as a refusal with the guard's name in the reason, as it treats a failing policy provider today. A call that is asked for twice by two guards produces one approval; the strictest answer is kept and the reasons are joined, as `matchedRule` is joined today.

## Verification and rollout

Each batch lands with its tests and is reviewed separately. None of the batches persists state, so a rollback is the removal of the batch's component from the list; no configuration is migrated.

| Batch | Focused check | Integration prerequisite |
| --- | --- | --- |
| 1 | `bash -c "sudo apt-get install x"` is refused; `bash -c "ls"` runs; `echo "text (in parentheses)"` is refused as unreadable | `HarnessPermissionRailTest`, with the policy disabled, shows the refusal still holds; `CommandToolProviderTest` shows the runtime refusing the same commands when it is asked directly |
| 2 | `rm -rf` of a directory of 150 entries asks; of 50 entries runs; a directory without read permission asks | A temporary directory tree for the count |
| 3 | A metadata address is refused to `fetch_webpage`; `localhost` is allowed by the URL rules and refused by the default connection policy | `fetch_webpage` built with a stub HTTP client |
| 4 | `kill` of the current process number is refused; `kill` of an unrelated number is not refused by the guard | A spawned child process for the child case |

A signal to roll back is an approval rate that rises after a batch without a change in what users ask, or a refused call that a user names as harmless. Batch 1 is the one to watch: it is the only batch that refuses commands that run today.

### Open questions

1. **Should a wrapped command ask, as in the reference?** The reference asks for every command with a substitution. This design refuses only what the hard refusal names and what cannot be read. The product owner decides; the change is one branch.
2. **Should an unreadable command ask instead of refuse?** Refusing is safer; asking keeps the user in control. This design refuses. The two choices interact: a product that asks for every substitution should ask here too.
3. **Should the delete counter be on without soft delete?** This design says yes. The alternative is the reference behaviour, which leaves the counter off on Java.
4. **Should the hard refusal move from the adapter into agent-core-java?** It lives in `CommandRiskClassifier` in the adapter and is handed to `CommandGuard` as a parameter. Moving both into agent-core-java would put the scanner next to `ShellAst`, but they would still be asked from the rail and not through `PermissionEngine`, for the reason under O1. Not needed for this batch.
5. **Which process identity does the enterprise edition protect?** Several tenants share one AgentServer process, so the guard protects that process for every tenant. Whether a tenant should be prevented from stopping a process of another tenant is not decided here.
6. **Is a network destination guard needed on Java now?** The Java harness registers `fetch_webpage`, so the guard has one tool to inspect from the start; the search tools reach a provider of their own and are not judged by it. `fetch_webpage` already refuses inner addresses at execution time (see the limits of batch 3); the guard adds a check that `SSRF_PROTECT_ENABLED` cannot switch off, a refusal that enters the approval record, and host name rules. Whether one tool justifies the batch before a second network tool is registered is a decision for the product owner.

### Documents this note changes when a batch lands

- [Permission rail decisions](../../specs/harness_permissions/S_02_permission-rail-decisions.md) gains the guards and their defaults.
- [Permission checks and effective rules](https://gitcode.com/openJiuwen/agent-core-java/blob/develop/.agents/agent-docs/specs/harness/S_08_security-engine.md) of agent-core-java gains the guard list.
- [Permission policy of the AgentServer](../active/D_20261224_agentserver-permission-policy.md) closes its last paragraph, which leaves the guards as a separate decision.

When a decision is recorded, this note moves to `active/` and the register links it.
