---
name: jw-dev
description: "Implement or investigate a scoped agent-runtime-java change from its HTTP entry point through the orchestrator, handlers and tests."
---

# Implement a service change

> Source · openJiuwen contributors, [agent-runtime-java @ dd1d4de9](https://gitcode.com/openJiuwen/agent-runtime-java/blob/dd1d4de96cbae4221bc772d572985b304cf85622/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core-java @ 05258711e55872ab90a31bece3f782298c81c8f3](https://gitcode.com/openJiuwen/agent-core-java/tree/05258711e55872ab90a31bece3f782298c81c8f3/.agents), GitCode, 2026 (code repository).

1. Follow the [caller and state flow](references/context-and-flows.md). Establish the owning module from the class package. Distinguish a contract in `spec` from its binding in an adapter and its use in a controller. For a change that crosses modules, use the [planning outline](references/feature-development-plan-template.md). For an AgentServer, E2A or permission change, see the [AgentServer entry points](references/agentserver-documentation.md).
2. Describe the smallest observable delta with [behavior evidence](references/behavior-evidence.md). For a regression, consult the [fix workflow](../../../.claude/skills/devflow-fix/SKILL.md).
3. Keep the diff local to the owning module and check the dependency direction against the [architecture rules](../../../.claude/rules/architecture.md). Apply the relevant [coding standard](../../../.claude/rules/coding-standard.md), [concurrency guidance](../../../.claude/rules/concurrency.md) and [failure checks](references/defensive-patterns.md). Use [focused tests](../jw-testing/SKILL.md) to close the loop.
4. Refresh affected user guides under `documents/zh/` and current [specifications](references/spec-template.md). For a [feature record](assets/templates/feature.md), follow the [history guidance](references/development-memory.md). For a fix, use the [fix outline](assets/templates/bugfix.md) in the related issue or pull request.
