# Working on agent-runtime-java

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/tree/dd1d4de96cbae4221bc772d572985b304cf85622), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Use the [repository instructions](../AGENTS.md) for the build, style and review rules; they also name this directory the [main line](../AGENTS.md#documentation-main-line) for design, specifications and delivery records. The [documentation guide](agent-docs/INDEX.md) links service behavior to Java source and tests. The [specification index](agent-docs/specs/INDEX.md) is the fastest way to look up an endpoint contract or subsystem.

## Start with a question

| Question | First stop |
| --- | --- |
| Who owns a request, a stream or an authorization decision? | [Module boundaries and execution diagrams](agent-docs/architecture/INDEX.md) |
| What does an endpoint return on invalid or missing input? | [Current contracts](agent-docs/specs/INDEX.md) |
| Why was a path changed? | [Selected changes with Git evidence](agent-docs/DOCUMENT_HISTORY_INDEX.md) |
| Where can I outline a new solution? | [Design notes and lifecycle](agent-docs/designs/README.md) |

## Contributor workflows

| Skill | Use it for |
| --- | --- |
| [jw-coding-flow](skills/jw-coding-flow/SKILL.md) | Choose a route for an implementation, investigation or documentation task. |
| [jw-design](skills/jw-design/SKILL.md) | Separate current behavior from a proposal and maintain links to evidence. |
| [jw-dev](skills/jw-dev/SKILL.md) | Trace controller call sites, implement a change and record its effects. |
| [jw-testing](skills/jw-testing/SKILL.md) | Select the Maven module and reproduce a boundary with JUnit. |
| [jw-review](skills/jw-review/SKILL.md) | Review an endpoint contract, a dependency edge or a resource lifetime against its tests. |

## From a process artifact to an archive

[DevFlow](../.claude/skills/using-devflow/SKILL.md) runs a work item through specification, design, TDD and review, and keeps its working files under `features/<id>/`. The work item directory holds the state of one delivery. This directory is the long-lived layer that survives after a work item closes:

| DevFlow stage | Artifact to promote | Destination here |
| --- | --- | --- |
| `devflow-specify` | Accepted behavior and acceptance criteria | A [specification](agent-docs/specs/INDEX.md) once the change lands |
| `devflow-design` | A decision that still constrains later work | The [design register](agent-docs/designs/README.md) |
| `devflow-fix` | Reproduction, cause and regression | A [fix record](agent-docs/bugfix/README.md) |
| `devflow-ship` | What a caller can now observe | A [feature record](agent-docs/features/INDEX.md) and the [history index](agent-docs/DOCUMENT_HISTORY_INDEX.md) |

The [repository instructions](../AGENTS.md#documentation-main-line) declare these destinations as this repository's override of the DevFlow defaults, so `devflow-ship` promotes here rather than to `docs/ar-specs/`. Promote the conclusion, not the working files: review rounds, plan checkboxes and traceability tables stay in the work item directory. See [document lifecycle](skills/jw-design/references/lifecycle.md) for the event-to-update mapping.

These workflows link to the existing [architecture rules](../.claude/rules/architecture.md) and [development guides](../.claude/skills/using-devflow/SKILL.md). Pick the guidance relevant to the task. The [contribution guide](../CONTRIBUTING.md) covers the pull request process.
