---
description: Shared instructions for AI coding assistants in agent-runtime-java.
---

# AGENTS.md

Shared instructions for AI coding assistants working in `agent-runtime-java`.
Keep this file specific, factual, and cross-tool. Prefer nearby code and
tests over assumptions.

Root `pom.xml` is the canonical source of truth for versions and tooling
settings; the reactor lives under `service/`.

## What This Repo Is

This repository packages **Agent Core** (`agent-core-java`) into a
deployable **Agent Service** (HTTP + A2A). Module layout under `service/`:

- `agent-service-spec/`: framework-neutral service contracts — DTOs, SPI
  (`AgentHandler`, `ServeOrchestrator`, `QueryStreamObserver`), paths, and
  security annotations. Zero Spring dependencies; stays stable and small.
- `agent-service-adapters/`: adapter implementations binding the spec to
  Agent Core (`adapters-agentcore`), common middleware/external-call
  infrastructure (`adapters-common`), and vendor integrations.
- `agent-service-app/`: Spring Boot application — auto-configurations,
  REST/A2A controllers, orchestrators, task stores. The only module that
  owns HTTP ingress.
- `agent-service-demo/`: runnable demo apps and focused scenario examples
  (`example/*`) for redis, a2a, security, sandbox, memory, deepagent, etc.
- `documents/zh/`: user-facing guides. Update the relevant page and
  `documents/zh/SUMMARY.md` when adding topics or changing public behavior.

## Instruction Priority

- Follow system, tool, and user instructions first, then this file, then
  module-local docs (`CONTRIBUTING.md`, documents).
- Before changing behavior, inspect the touched module, its exported
  surface, and nearby tests/examples.
- Prefer small, targeted diffs. Do not refactor unrelated areas
  opportunistically.

## Documentation Main Line

`.agents/` is the main line for design, specifications and delivery records.
Start there, whether the task is an investigation, a review or a whole work
item:

- `.agents/README.md` routes a question to the page or skill that answers it.
- `.agents/skills/jw-*/` hold the entry skills for design, development,
  testing and review. They link to the deeper guidance when a task needs it.
- `.agents/agent-docs/` holds what stays true after a work item closes:
  current contracts under `specs/`, the design register under `designs/`,
  module boundaries under `architecture/`, and feature and fix records under
  `features/` and `bugfix/`.

`.claude/` is a referenced component library, not a second entry point. Its
rules (`coding-standard.md`, `architecture.md`, `test-flow.md`) and its
DevFlow skills supply depth on a topic; read them when a `.agents` page or the
task points there.

### DevFlow working files and promotion targets

When a task runs as a DevFlow work item, this repository overrides the
default long-lived document locations that `devflow-ship` and `using-devflow`
describe:

| Working file | Promote to | Keep |
| --- | --- | --- |
| `spec.md` | `.agents/agent-docs/specs/<topic>/S_<nn>_<slug>.md` | The accepted behavior as the branch now behaves. Split it by topic. |
| `design.md` | `.agents/agent-docs/designs/active/`, moved to `archive/` once the work item closes | Only decisions that still constrain later work. |
| `component-design-draft.md` | `.agents/agent-docs/architecture/` | The revised module boundary. |
| `closeout.md` | A record under `features/` or `bugfix/`, plus `DOCUMENT_HISTORY_INDEX.md` | What a caller can now observe. |

The work item directory stays at the DevFlow default, `features/<id>/`, and is
kept in place for traceability. Review rounds, plan checkboxes and
traceability tables stay with the work item; they are not promoted. A
specification, a feature record or a fix record follows the
[document metadata](.agents/skills/jw-design/references/document-metadata.md)
header. A design note follows the
[design outline](.agents/skills/jw-design/assets/templates/design.md) and the
rules in the [design register](.agents/agent-docs/designs/INDEX.md). Register
each promoted page in its nearest index, as the
[document lifecycle](.agents/skills/jw-design/references/lifecycle.md)
describes.

## Core Architecture Rules

- **Module boundary discipline**: `spec` → `adapters` → `app` (one-way).
  Never let spec depend on adapters/app; never let adapters depend on app.
  Controllers must call `ServeOrchestrator`, never Core `Runner` directly.
- Changes to Agent Core primitives belong in
  [agent-core-java](https://gitcode.com/openJiuwen/agent-core-java), not
  here. This repo owns ingress, orchestration, and adapters only.
- Public API changes in `agent-service-spec` are deliberate and documented:
  spec is consumed by external service developers.
- A2A SDK (`org.a2aproject.sdk`) integration lives in `agent-service-app`
  (`controller/a2a`, `autoconfigure`). Protocol-boundary code may use Gson
  (the SDK's wire format); everything else uses Jackson. Do not mix.
- Auto-configurations (`*AutoConfiguration.java`) are the extension points
  of the app module: `@ConditionalOnMissingBean` first, then
  `@ConditionalOnProperty` gates; preserve that order when adding beans.
- Task store implementations (`InMemoryTaskStore`, `RedisTaskStore`,
  `WriteThrottlingTaskStore`) are interchangeable behind the SDK
  `TaskStore` interface; selection is driven by
  `checkpointer.type` config (`in_memory` / `redis` / extension providers).

## Build Layout and Commands

The Maven reactor root for code is `service/` (root pom manages versions
and dependencyManagement for the whole repo). Run with JDK 17 or newer:

- Build and install: `mvn clean install -DskipTests` (from `service/`)
- Run default tests: `cd service && mvn clean test`
- Single module with dependencies: `mvn -pl agent-service-app -am clean test`
- Run the demo: `mvn -pl agent-service-demo -am spring-boot:run`
- Surefire includes `**/*Test.java`, `**/*Tests.java`, and `**/*IT.java`
  — integration tests run with the normal test phase; some need Redis or
  other middleware (check test class Javadoc before running locally).
- Requires `agent-core-java` installed locally (or from the configured
  repository); the pinned version lives in root `pom.xml`
  `dependencyManagement` as a literal version.

## Java & JDK 17 Notes

- Source and target: Java 17. Use JDK 17 features (records, sealed
  classes, pattern matching for instanceof, text blocks) where
  appropriate.
- Lombok is not used in this repo — write explicit code.
- Jackson for JSON in service/adapters code. Gson appears only at the A2A
  SDK protocol boundary (`JsonUtil`/`GsonBuilder` in `controller/a2a`);
  keep new code on Jackson unless implementing an SDK type.
- SLF4J directly for logging: `private static final Logger log =
  LoggerFactory.getLogger(X.class)`. Do not introduce the Core
  `Loggers` facade here — runtime modules own their logging.
- Spring Boot 3.x: constructor injection, no field `@Autowired` on new
  beans (existing field injection for optional hooks is legacy, don't
  copy it).
- Do not use `Executors.newCachedThreadPool()` /
  `newFixedThreadPool()` — create `ThreadPoolExecutor` explicitly with a
  bounded queue and named threads (`threadFactory(...)` helpers exist in
  `A2AAutoConfiguration`).

## Coding Standards and Verification

- Follow the full rule set in `.claude/rules/` (see Reference Guides
  below); it encodes the same Huawei CodeArts 124-rule base as
  agent-core-java plus runtime-specific conventions.
- Use UTF-8, four-space indentation, explicit imports, and the
  surrounding project's Java style.
- Inspect the affected behavior and reuse existing test coverage. Add
  regression coverage when a meaningful gap exists; do not add tests
  mechanically.
- Run relevant tests for the affected module and `git diff --check` for
  whitespace. Investigate failures without weakening assertions or
  skipping checks.
- `IT` tests requiring external services document their prerequisites;
  run them when relevant to the change.
- Preserve unrelated changes and developer-local configuration. Report
  checks actually run, their results, and any unavailable verification.

## Reference Guides

- Design, specifications and delivery records (the main line):
  [`.agents/README.md`](.agents/README.md),
  [behavior guide](.agents/agent-docs/INDEX.md),
  [specifications](.agents/agent-docs/specs/INDEX.md)
- Full coding standards (144 rules):
  `.claude/skills/coding-standard-full/SKILL.md`
- Coding standards quick reference: `.claude/rules/coding-standard.md`
- Performance tuning (JDK 17 baseline): `.claude/skills/performance-tuning/SKILL.md`
- JVM production troubleshooting: `.claude/skills/jvm-troubleshoot/SKILL.md`
- Refactoring standards and process: `.claude/skills/refactor-guide/SKILL.md`
- Agent Team quick build guide: `.claude/skills/agent-team-guide/SKILL.md`
- Workflow application guide: `.claude/skills/workflow-guide/SKILL.md`
- Architecture boundaries: `.claude/rules/architecture.md`
- Testing conventions: `.claude/rules/test-flow.md`
- Dependency rules (incl. a2a-sdk/gson/protobuf compatibility):
  `.claude/rules/dependency-management.md`
- Dev workflow skills (specify/design/tdd/clean-code/review/fix/ship):
  `.claude/skills/devflow-*/`; promotion targets are overridden above
- DevFlow entry point and workflow selection: `.claude/skills/using-devflow/`
- Templates and test scenarios: `.claude/templates/`, `.claude/test-scenarios/`
- Permissions and env vars: `.claude/settings.json`
