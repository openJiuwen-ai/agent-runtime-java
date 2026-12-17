---
name: jw-coding-flow
description: "Choose the agent-runtime-java workflow for an investigation, feature, fix, documentation update or review."
---

# Choose a service work path

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

Read [AGENTS.md](../../../AGENTS.md) and inspect the working tree. Identify the entry point and affected Maven module from the [architecture map](../../agent-docs/architecture/INDEX.md). Respect existing changes and select only the steps the task calls for.

| Request | Route |
| --- | --- |
| Explain a behavior | Start in [current contracts](../../agent-docs/specs/INDEX.md), read the linked Java method and tests, and report the scope of the evidence. |
| Compare implementation options | Use [jw-design](../jw-design/SKILL.md) and the relevant [design guidance](../../../.claude/skills/devflow-design/SKILL.md). |
| Add a capability or fix a regression | Trace the caller with [jw-dev](../jw-dev/SKILL.md). Capture a useful boundary in [jw-testing](../jw-testing/SKILL.md). |
| Change a document | Check paths, examples and claims against the branch. Keep proposals separate from current contracts. |
| Review work | Use [jw-review](../jw-review/SKILL.md) and the [contribution guide](../../../CONTRIBUTING.md). |
| Run a whole work item from requirement to delivery | Use [DevFlow](../../../.claude/skills/using-devflow/SKILL.md). Its working files stay under `features/<id>/`; promote the results to this directory as the [document lifecycle](../jw-design/references/lifecycle.md) describes. |

Close with the observed result, affected files, checks actually performed and any remaining uncertainty.
