# applications: Java ports of the agent-runtime Python applications

This Maven reactor holds Java ports of the Python applications in
[openJiuwen/agent-runtime](https://gitcode.com/openJiuwen/agent-runtime) (branch `develop`;
code repository, unverified against a tagged release). The goal is behavioural parity: same
HTTP paths and status codes, JSON field names, error bodies, Redis keys and Lua scripts, DB
tables and environment variables, so a Java service can replace its Python counterpart without
changing the frontend, the database or the configuration.

| Module | Ported from | Port | Notes |
|---|---|---|---|
| [`runtime-foundation`](runtime-foundation) | `foundation/openjiuwen_runtime/foundation/**` and the parts of `service/openjiuwen_runtime/service/**` the apps import | library | DB handler (SQLite, MySQL, PostgreSQL, GaussDB, H2), config contract, link mTLS security, audit, envelopes and errors, Redis CAS helpers. API index: [`FOUNDATION_API.md`](runtime-foundation/FOUNDATION_API.md) |
| [`agent-runtime`](agent-runtime) | `applications/agent_runtime` | 8091 | Session orchestration: session manager, resource manager (Kubernetes / subprocess), evaluation. Differences: [`PARITY.md`](agent-runtime/PARITY.md) |
| [`manager/identity-center`](manager/identity-center) | `applications/manager/identity_center` | 8770 | Authentication, IAM (users, orgs), OIDC federation |
| [`manager/manager-server`](manager/manager-server) | `applications/manager/manager_server` | 8765 | Management API: instances, templates, approvals, quotas, import/export, deployments. Differences: [`PARITY.md`](manager/manager-server/PARITY.md) |
| [`manager/manager-web`](manager/manager-web) | `applications/manager/manager_web` (UI copied unchanged) + `manager_server/manager_web.py` | 5273 | Serves the React UI and relays API calls. See its [`README.md`](manager/manager-web/README.md) |

Apps depend only on `runtime-foundation`, never on each other. How the port is organised (name
mapping from Python modules to Java classes, framework mapping, code rules) is described in
[`PORTING.md`](PORTING.md). Notes the porting agents left about each module's base layer are
under `<module>/docs/porting/`.

## Build

Requirements: JDK 17+ and Maven 3.9; `agent-core-java` (version pinned in the root `pom.xml`)
must be resolvable, because the root pom imports its BOM.

```bash
cd applications
mvn clean install                 # all modules, with tests
mvn clean install -Pfrontend      # also builds the Manager UI (downloads Node and npm locally)
```

Each app module produces a library jar and a runnable `target/<module>-<version>-exec.jar`.

Fast checks that do not touch `target/` (safe to run in parallel):

```bash
tools/javac-check.sh <module-dir> [path-filter] [--tests]
tools/junit-run.sh <module-dir> '<test class regex>'
```

## Run locally

All services read the same environment variable names and `.env` files as the Python services.

```bash
# Identity center (SQLite identity.db, seeded admin account)
IDENTITY_ADMIN_PASSWORD=change-me java -jar manager/identity-center/target/identity-center-*-exec.jar

# Manager server (SQLite manager.db), offline development mode. It starts without Redis or
# Kubernetes; authenticated calls still need RS256 tokens whose public key is served at
# IDENTITY_PUBLIC_KEY_URL (normally the identity center), exactly as in Python.
MANAGER_LOCAL_DEV=true MANAGER_DEV_OFFLINE=true java -jar manager/manager-server/target/manager-server-*-exec.jar

# Manager UI (build with -Pfrontend first)
java -jar manager/manager-web/target/manager-web-*-exec.jar

# Agent runtime in local mode: SQLite + fake Kubernetes + in-process Redis
AGENT_RUNTIME_MODE=local java -jar agent-runtime/target/agent-runtime-*-exec.jar
```

Server mode for `agent-runtime` needs a real Redis (AOF or RDB enabled), MySQL or PostgreSQL and
Kubernetes access, configured with the variables of the Python `agent_runtime.server.env.example`.

## Verification status

Tests were ported from the Python test suites package by package, and each Java class was
compared with its Python origin.

| Module | Tests | Result |
|---|---|---|
| runtime-foundation | 248 | pass |
| agent-runtime | 1001 | pass (two consecutive full runs) |
| identity-center | 590 | pass |
| manager-server | 2071 | pass |
| manager-web | 61 | pass; UI builds with Vite |

Each app was also started locally (SQLite, local or dev mode) and probed over HTTP. Tests that
need a real cluster, real DNS or the external Gateway were not ported; their logic is covered
with fakes where possible. The remaining known differences from Python, each with its impact
and the reason it was kept, are listed in the `PARITY.md` files.
