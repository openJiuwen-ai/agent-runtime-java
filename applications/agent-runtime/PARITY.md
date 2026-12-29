# agent-runtime: parity with the Python service

This module is the Java port of `applications/agent_runtime` from
[openJiuwen/agent-runtime](https://gitcode.com/openJiuwen/agent-runtime) (branch `develop`; code
repository, unverified against a tagged release). The Python source used for the comparison is the
read-only checkout at `../../reference/agent-runtime-py/applications/agent_runtime`, together with the
design documents in `../../reference/agent-runtime-py/.agents/agent-docs/specs/agent_runtime/`.
The porting rules (name mapping, framework mapping, code rules) are in [`../PORTING.md`](../PORTING.md).

The goal is behavioural parity: the same HTTP paths, status codes, JSON error envelopes, Redis keys and
Lua scripts, table definitions and environment variables, so that a Python deployment can be replaced
without changing the frontend, the database or the configuration.

Status on 2026-12-18: `mvn -o test` passes twice in a row (1001 tests, 0 failures, 0 errors, 0 skipped
in each run) and `mvn -o -q package -DskipTests` builds `target/agent-runtime-0.1.6-exec.jar`.

## How the port was verified

### Unit and integration tests per package

The Python unit and integration tests that cover the same behaviour were ported test by test (JUnit 5,
AssertJ, Mockito; names follow `method_scenario_expected` with Given/When/Then comments). Redis is the
in-process [jedis-mock](https://github.com/fppt/jedis-mock) server (code repository), which runs the Lua
scripts and supports WATCH/MULTI, on a random loopback port. The database is a temporary SQLite file.
K8s is the ported `FakeK8sPodClient`, or the fabric8 mock server for the real
client.

| Package | Test classes | Tests | What it covers |
|---|---|---|---|
| `com.openjiuwen.agentruntime` (root) | 24 | 203 | Settings and env parsing, CLI startup, logging setup, job runner and leader election, link mTLS and link binding, metrics, visualization API, HTTP smoke, corner cases, infra faults, Lua and no-Lua Redis modes, forced config refresh (`test_force_refresh.py` R1-R8), local-mode boot, two-replica tests |
| `...resourcemanager` | 21 | 227 | RM state and Lua scripts, no-Lua WATCH paths, orchestrator (acquire, deploy lock, follower gate), sweeper (spec parsing, sunset drain, resilience), fake/real/subprocess pod clients, process termination, health-probe proxies, link material sync |
| `...sessionmanager` | 23 | 484 | SM state and Lua scripts, no-Lua placement, route flow, routing-mode provisioning, scope affinity hold, config store and container specs, handlers and DB error mapping, sweeper, periodic refresher |
| `...evaluation` | 7 | 87 | Evaluation collector, state, rules, scope telemetry buffer, LLM client and evaluator |
| **Total** | **75** | **1001** | |

Concurrency tests run real threads against the shared Redis and loop enough to expose races while
finishing in seconds. The no-Lua route test keeps the Python schedule (one worker thread, like one
asyncio event loop over fakeredis) and adds a truly parallel variant that checks the invariants: no gate
is oversold, no placeholder leaks, and client retries converge to the gate capacity. The test classes
that were reported as flaky before (`JobRunnerTest`, `RoutingProvisionTest`, `NoLuaModeTest`,
`MultiReplicaTest`) passed in both full Maven runs and in four further isolated runs.

### Local-mode boot with embedded Redis

`LocalModeApplicationTest` boots the whole Spring application with `AGENT_RUNTIME_MODE=local` on a random
port. As in Python `main.py` (where local mode uses `FakeRedis()`), the Java port starts an in-process
Redis (`LocalRedisServer`, jedis-mock on a loopback port) and ignores `OPENJIUWEN_SERVICE_REDIS_URL`. The
test also uses a SQLite file, the fake K8s client and every background job. It checks the two smoke
contracts from `tests/integration/test_http_smoke.py` that need no configuration: `/healthz` reports the
instance id, and a route with no scope configured returns the 503 `CONFIG_NOT_FOUND` envelope with no
`retry_after` and with the metadata echoed. `CliStartupTest` covers the `--mode local|server` command line
and the startup validation of the settings.

### Two replicas

`MultiReplicaTest` ports `tests/integration/test_multi_replica.py` and its `_dual_harness.py`. It runs two
complete application contexts, each with its own system context and background jobs, on one shared
in-process Redis, one SQLite file and one fake K8s. It checks:

- distinct instance ids over shared state;
- session affinity when routes alternate between replicas;
- no over-admission in a burst across replicas;
- deploy-lock competition, where a follower reuses the leader's pod;
- the strict follower cap, and the follower failing when the leader's deploy fails;
- reuse of the other replica's warm pod;
- idempotent replay across replicas;
- a config sync on one replica taking effect on the other, including the split contract;
- one leader per epoch;
- sweeper tick exclusion and convergence when sweepers run on both replicas.

## Remaining known differences from Python

These are the differences that reviewers found and that are still open after the fix round. Items found
and then fixed are not listed. Fixed items include:

- strict JSON parsing of `pod_spec_json`;
- the exit-code text after a signal death;
- process-group termination on hosts with `setsid`;
- `trust_env` proxy handling of the base health probe;
- SQLite schema errors mapped to 503;
- the CLI log-level and `LinkMTLSConfig` hand-off;
- the `test_force_refresh.py` port;
- the patchable route budget margin.

| Area | Difference | Impact | Why kept |
|---|---|---|---|
| Process termination (`resourcemanager/Proc`, `ProcessGroups`) | Python starts the AgentServer child with `os.setsid` and kills the whole process group. Java starts it through the `setsid` utility and signals the group with `kill -SIG -- -pgid`. On hosts with no `setsid` binary (macOS, or minimal images without util-linux or Busybox), Java signals the child plus a snapshot of its descendants instead. | Only where `setsid` is missing: a grandchild that daemonized (left the process tree) before termination is not killed. Linux deployment images with util-linux behave like Python. | `ProcessBuilder` cannot run code between fork and exec. A full fix needs native code (JNI/JNA). |
| Exit-code text (`Proc.exitCodeText`) | The JDK reports a signal death as `128 + N`. Java maps exit values 129-159 to `-N`, as Python's `Popen.returncode` would show them. A child that really calls `exit(143)` is therefore shown as `-15`, where Python shows `143`. | Only the free-text `reason` of a dead subprocess pod. The AgentServer child does not use exit codes in that range. | The JDK gives no way to tell a signal death from a real exit status in that range. |
| No-Lua RM acquire under JVM thread concurrency (`ResourceNoLua`) | The retry semantics match Python (WatchError only, 5 attempts, the same backoff), and neither port has a per-scope lock in the RM no-Lua path. However, Java serves requests on many threads, while Python runs on one event loop. When about 30 callers acquire on one scope at the same instant, the 5 WATCH attempts can run out, and `route` returns WatchError (framework `internal`). | Only no-Lua mode (`AGENT_RUNTIME_REDIS_LUA=off`) under heavy same-scope bursts. Gates are never oversold, and a client retry succeeds (covered by `NoLuaModeTest.route_trulyParallelNoLua_neverOversellsAndConverges`). | Adding a lock that Python does not have would change the retry and fairness behaviour. Lua mode, the default, is not affected. |
| Base health probe proxy support (`EnvProxySelector`) | The base probe now honours `HTTP(S)_PROXY`, `ALL_PROXY` and `NO_PROXY` like httpx `trust_env=True`. Two cases still differ. The JDK client only speaks to plain HTTP proxies, so an `https://` or `socks5://` proxy URL makes the request fail, where httpx would use it. urllib's macOS and Windows system-proxy fallback is not read. | Only the base and fake probe path. The real K8s client's `probePodHealth` uses `trust_env=False` in both ports. | The JDK `HttpClient` has no HTTPS or SOCKS proxy support. |
| DB error mapping (`sessionmanager/Handlers.isInfraFailure`) | SQLite errors that `sqlite3` raises as `OperationalError`, plus connection, lock and timeout failures, map to 503 `STATE_UNAVAILABLE` as in Python. PostgreSQL grammar errors (SQLState 42xxx) stay 500. This follows asyncpg's `ProgrammingError`, but drivers or dialects that the Java mapping has not seen could classify a failure differently from SQLAlchemy. | A misclassified error gives 500 instead of 503 (or the reverse) for unusual database failures. | Spring's exception translation is not SQLAlchemy's, so the mapping covers the SQLite and PostgreSQL cases that were tested. |
| `rebind` target id (`sessionmanager/Handlers.handleRebind`) | For a `to` value that is a JSON list or object, Python `str()` gives a Python repr (`"['x']"`) and Java gives `"[x]"`. String and number values match. | A malformed request targets a different, non-existent session id. Both ports then fail the rebind the same way. | Edge case on invalid input only. |
| Config sync with a non-hashable `container_id` (`sessionmanager/ConfigStore.parsePayload`) | A JSON object used as a `container_id` is reported by Java as "not referenced by any template" (400 `INVALID_PARAMS`). Python raises `TypeError` (unhashable) and returns 500. | Invalid payload only. Java returns a client error where Python returns an internal error. | The Java behaviour is the stricter and safer one. |
| Startup error messages (`Config.envRedisLua`, `envScopeReindex`, `envDeployMode`) | The `key=repr(value)` prefix is the same, but the explanatory suffix is the English translation of the Python Chinese text (for example `only on|off accepted (default on)`). | Only the human-readable text of a startup failure. | Required by the English-only rule for messages and docs. |
| `/visualization/overview` runtime fields (`VisualizationApi`) | The `python` field reports `java.version`, and `platform` is built from `os.name-os.version-os.arch`. Field names are kept. | Dashboards show JVM data in these two informational fields. | Inherent to the runtime. |
| Test hook `create_app(instance_id=...)` | Python's test-only `instance_id` argument has no Java equivalent. The two-replica tests compare against each context's generated `instanceId()`, and the Python check `rm_sysctx.instance_id == instance_id` has no counterpart, because the RM context is folded into `OrchestratorSystemContext`. | Tests only; there is no runtime behaviour change. | A production hook that exists only for tests was not added. |

### Noted but not differences

- **Parallel routing-mode acquires** (`ResourceOrchestrator.acquire`, Python `LUA_ACQUIRE`): when truly
  parallel routes all see an empty candidate set, only one gets the idle pod. The others get
  `max_reached` and then `NoPodAvailable`. Both ports behave this way on real Redis. The Python test passes
  only because fakeredis runs the routes one after another.
- **`LinkMaterialSync` keep set** (runtime-foundation): it compares the resolved previous generation with
  unresolved children, exactly as Python does. On a destination path that contains a symlink, the
  previous generation is deleted early in both ports.
- **Visualization job count**: the Python test `test_visualization_overview` asserts 7 jobs, but
  `main.py` registers 8 (including `periodic_refresh`). The Python test is stale. The Java test asserts 8.
- **Scheduler wiring** (`Main`, `OrchestratorSystemContext`): the job names `rm_autoscale`, `rm_reclaim`,
  `rm_watch` and `rm_reconcile`, the tick timeouts and the event sink were checked against `main.py` and
  match.
